-- =============================================================================
-- OrgAuth· V36 · 应用角色授权补齐（部署后暴露的授权缺口）
--
-- 问题（虚机实测）：
--   新建部门返回 503 TS-COM-9017，服务端日志为
--     permission denied for table org_code_registry
--     ... PL/pgSQL function orgauth_org.fn_guard_org_code_reuse()
--   根因不是数据，也不是 RLS，而是**授权**：
--     V7 用 GRANT ... ON ALL TABLES 给 orgauth_app 授过一次权，而 ALL TABLES
--     只覆盖“执行那一刻已经存在”的表。V9 之后新建的业务表（org_code_registry、
--     各域导入批次、快照、隔离单元、集合、性能聚合……）都没有补授权。
--   V7 只为 orgauth_authz 配了 ALTER DEFAULT PRIVILEGES，因此 authz 的新表
--   碰巧大多有权限；其它四个 schema 的新表则完全没有。开发期一直用表属主
--   orgauth_migrator 连库，属主天然有权限，所以问题直到“应用改用 orgauth_app
--   连库 + 真实建部门”才暴露。
--
-- 本版做三件事：
--   1) 对五个 schema 里**当前已存在**的全部业务表重新下发最小读写授权；
--   2) 递归覆盖分区子表，并补序列/触发器函数权限；
--   3) 把 V7 及后续迁移里的**既有豁免逐条保留**，不因“补齐”而放宽：
--        · orgauth_core.schema_migration      ：app 完全不可见（V34）
--        · orgauth_core.tenant                ：只读 + 仅三列可 UPDATE（V7 §9.3）
--        · orgauth_core.module_registry       ：只读（V7 §9.3）
--        · orgauth_core.audit_log             ：只增，无 UPDATE（V7）
--        · authz_decision_log 及其全部分区     ：只增，无 UPDATE（V7）
--        · authz_assignment_snapshot          ：只增，无 UPDATE（V35 明确改回）
--        · authz_collection_member_snapshot   ：只增，无 UPDATE（V27）
--        · org_change_execution_log           ：只增，无 UPDATE（V14）
--        · import_batch_row（org/assign 两域） ：只增，无 UPDATE（V17）
--        · org_code_registry                  ：只增，无 UPDATE（V9 唯一性簿记）
--        · 其余表                              ：SELECT / INSERT / UPDATE
--        · 所有表                              ：不授 DELETE / TRUNCATE（D9）
--        · 唯一物理删除白名单 org_change_lock  ：保留 DELETE
--
-- 幂等：本文件只使用 GRANT / REVOKE / ALTER DEFAULT PRIVILEGES / DO 块，
--       可重复执行；DO 块按 pg_class 当前快照遍历，不依赖固定表清单。
-- 前置：V7 已创建 orgauth_app；V1..V35 已执行。
--
-- 【刻意不设置“表”的默认权限】这是本版的关键取舍：
--   如果给五个 schema 都补 ALTER DEFAULT PRIVILEGES ... ON TABLES，
--   未来由迁移角色新建的表会自动拿到授权，“忘记授权”将不再有任何信号——
--   verify.sql / CI 的反向断言也就永远不会红，等于把安全网关掉。
--   本版保留 V7 已有的 orgauth_authz 默认权限（历史语义，不回收），
--   其余 schema 的新表必须由后续迁移显式授权；漏了就会被 verify.sql
--   第 72/73 项与 ci.ps1 的“未授权业务表”检查立即拦下。
--   序列的默认权限不受此取舍影响（新序列没有敏感数据语义）。
-- =============================================================================

SET search_path = public;

-- -----------------------------------------------------------------------------
-- 0. 前置守卫：没有 orgauth_app 时直接失败，避免“脚本成功了但什么都没授”
-- -----------------------------------------------------------------------------
DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_app') THEN
        RAISE EXCEPTION 'V36 前置失败：角色 orgauth_app 不存在（V7 未执行？）';
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- 1. Schema USAGE 与序列默认权限
--
-- 表不做默认授权（理由见文件头）。生产/测试必须用 orgauth_migrator 执行迁移；
-- 若用 postgres 超管建库，需在全部迁移后由超管补跑本文件（见部署文档 §4.1），
-- 否则 V36 的授权对象仍是 postgres 名下的表，应用仍可能缺权限。
-- -----------------------------------------------------------------------------
GRANT USAGE ON SCHEMA orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, orgauth_int
    TO orgauth_app;

-- 序列：当前没有业务序列（主键由应用侧 IdGenerator 生成），但未来若新增
-- serial/identity 列，应用需要 USAGE/SELECT 才能取到 nextval。
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA
    orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, orgauth_int
    TO orgauth_app;

ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_core   GRANT USAGE, SELECT ON SEQUENCES TO orgauth_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_org    GRANT USAGE, SELECT ON SEQUENCES TO orgauth_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_assign GRANT USAGE, SELECT ON SEQUENCES TO orgauth_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_authz  GRANT USAGE, SELECT ON SEQUENCES TO orgauth_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_int    GRANT USAGE, SELECT ON SEQUENCES TO orgauth_app;

-- -----------------------------------------------------------------------------
-- 2. 表权限：按当前 pg_class 快照逐表校正（含分区子表）
--
-- 为什么逐表而不是一句 ALL TABLES：
--   · 需要按表表达“只增 / 只读 / 列级更新”等不同语义，粗粒度 GRANT 做不到；
--   · 分区子表与父表的 ACL 是独立的，INSERT 经父表路由时 PG 会同时校验分区 ACL，
--     只给父表授权在生产上仍会 permission denied。
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    r                    record;
    v_key                text;
    v_append_only        boolean;
    v_read_only          boolean;
    v_log_partition      boolean;
    v_cnt                int := 0;
BEGIN
    FOR r IN
        SELECT n.nspname AS sch, c.relname AS tbl, c.oid AS relid
          FROM pg_class c
          JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
           AND c.relkind IN ('r','p')
         ORDER BY 1, 2
    LOOP
        v_key := r.sch || '.' || r.tbl;

        -- 实例级迁移台账：不属于任何业务域，应用不可见（V34 的明确设计）
        IF v_key = 'orgauth_core.schema_migration' THEN
            EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM orgauth_app', r.sch, r.tbl);
            CONTINUE;
        END IF;

        -- 只读表：tenant / module_registry（V7 §9.3 豁免，不能因为“补齐”放开写）
        v_read_only := v_key IN ('orgauth_core.tenant', 'orgauth_core.module_registry');

        -- 只增表：INSERT 之后不允许 UPDATE（审计、台账、快照、唯一性簿记）
        v_append_only := v_key IN (
            'orgauth_core.audit_log',
            'orgauth_org.org_change_execution_log',
            'orgauth_org.import_batch_row',
            'orgauth_assign.import_batch_row',
            'orgauth_org.org_code_registry',
            'orgauth_authz.authz_assignment_snapshot',
            'orgauth_authz.authz_collection_member_snapshot'
        );

        -- 决策日志是分区父表；分区子表同样要按“只增 + 无 UPDATE”处理。
        -- 不写死分区名，避免新月份分区在 V36 之后再次漏授权。
        v_log_partition := r.sch = 'orgauth_authz' AND (
            r.tbl = 'authz_decision_log'
            OR EXISTS (
                SELECT 1
                  FROM pg_inherits i
                 WHERE i.inhrelid = r.relid
                   AND i.inhparent = 'orgauth_authz.authz_decision_log'::regclass
            )
        );

        -- 先保证 SELECT：这是“能读”的底线，也是 verify.sql / CI 的覆盖口径
        EXECUTE format('GRANT SELECT ON TABLE %I.%I TO orgauth_app', r.sch, r.tbl);

        IF v_read_only THEN
            EXECUTE format('REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON TABLE %I.%I FROM orgauth_app',
                           r.sch, r.tbl);
        ELSIF v_append_only OR v_log_partition THEN
            EXECUTE format('GRANT INSERT ON TABLE %I.%I TO orgauth_app', r.sch, r.tbl);
            EXECUTE format('REVOKE UPDATE, DELETE, TRUNCATE ON TABLE %I.%I FROM orgauth_app',
                           r.sch, r.tbl);
        ELSE
            EXECUTE format('GRANT INSERT, UPDATE ON TABLE %I.%I TO orgauth_app', r.sch, r.tbl);
            EXECUTE format('REVOKE DELETE, TRUNCATE ON TABLE %I.%I FROM orgauth_app',
                           r.sch, r.tbl);
        END IF;

        -- D9 唯一白名单：变更结束必须 DELETE 锁行释放互斥锁
        IF v_key = 'orgauth_org.org_change_lock' THEN
            EXECUTE format('GRANT DELETE ON TABLE %I.%I TO orgauth_app', r.sch, r.tbl);
        END IF;

        v_cnt := v_cnt + 1;
    END LOOP;

    RAISE NOTICE 'V36: 已校正 % 张业务表（含分区子表）的 orgauth_app 授权', v_cnt;
END
$do$;

-- -----------------------------------------------------------------------------
-- 3. V7 §9.3 列级豁免：tenant 只允许递增 policy_version（B8 同事务 +1）
--    表级 UPDATE 已在第 2 步被收回；这里只补三列的列级授权。
-- -----------------------------------------------------------------------------
GRANT UPDATE (policy_version, updated_by, updated_at)
    ON TABLE orgauth_core.tenant TO orgauth_app;

-- -----------------------------------------------------------------------------
-- 4. 函数 EXECUTE：触发器函数必须可执行
--
-- 只授“被触发器引用的函数”，不做 GRANT ALL FUNCTIONS（避免把内部辅助函数
-- 一并放开）。已在 V25/V29 显式授权的刷新函数保持原样，不在此处重复。
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    r record;
    v_cnt int := 0;
BEGIN
    FOR r IN
        SELECT DISTINCT n.nspname AS sch,
                        p.proname  AS fn,
                        pg_get_function_identity_arguments(p.oid) AS args
          FROM pg_trigger t
          JOIN pg_proc p        ON p.oid = t.tgfoid
          JOIN pg_namespace n   ON n.oid = p.pronamespace
         WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
           AND NOT t.tgisinternal
         ORDER BY 1, 2, 3
    LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %I.%I(%s) TO orgauth_app',
                       r.sch, r.fn, r.args);
        v_cnt := v_cnt + 1;
    END LOOP;

    RAISE NOTICE 'V36: 已授予 % 个触发器函数的 EXECUTE 权限', v_cnt;
END
$do$;

-- -----------------------------------------------------------------------------
-- 5. 自检：授权覆盖与豁免必须同时成立，否则本迁移直接失败
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    v_missing    text;
    v_d9_bad     int;
    v_whitelist  boolean;
BEGIN
    -- 5.1 orgauth_org / orgauth_assign / orgauth_authz 的每张业务表（含分区）都必须可 SELECT
    SELECT string_agg(x.tbl, ', ' ORDER BY x.tbl)
      INTO v_missing
      FROM (
            SELECT n.nspname || '.' || c.relname AS tbl
              FROM pg_class c
              JOIN pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname IN ('orgauth_org','orgauth_assign','orgauth_authz')
               AND c.relkind IN ('r','p')
               AND NOT has_table_privilege('orgauth_app', c.oid, 'SELECT')
           ) x;
    IF v_missing IS NOT NULL THEN
        RAISE EXCEPTION 'V36 自检失败：orgauth_app 仍缺 SELECT 的业务表：%', v_missing;
    END IF;

    -- 5.2 台账必须保持对 app 不可见（防止“补齐”顺手放宽 V34 的最小权限）
    IF has_table_privilege('orgauth_app', 'orgauth_core.schema_migration', 'SELECT') THEN
        RAISE EXCEPTION 'V36 自检失败：orgauth_core.schema_migration 不应授予 orgauth_app';
    END IF;

    -- 5.3 列级豁免必须保持：tenant 表级不可写，但三列可 UPDATE
    IF has_table_privilege('orgauth_app', 'orgauth_core.tenant', 'UPDATE') THEN
        RAISE EXCEPTION 'V36 自检失败：tenant 不应有表级 UPDATE（只允许列级）';
    END IF;
    IF NOT has_column_privilege('orgauth_app', 'orgauth_core.tenant', 'policy_version', 'UPDATE')
       OR NOT has_column_privilege('orgauth_app', 'orgauth_core.tenant', 'updated_by', 'UPDATE')
       OR NOT has_column_privilege('orgauth_app', 'orgauth_core.tenant', 'updated_at', 'UPDATE') THEN
        RAISE EXCEPTION 'V36 自检失败：tenant 的 policy_version/updated_by/updated_at 列级 UPDATE 缺失';
    END IF;

    -- 5.4 其它只读/只增豁免
    IF has_table_privilege('orgauth_app', 'orgauth_core.module_registry', 'INSERT')
       OR has_table_privilege('orgauth_app', 'orgauth_core.module_registry', 'UPDATE') THEN
        RAISE EXCEPTION 'V36 自检失败：module_registry 应为只读';
    END IF;
    IF has_table_privilege('orgauth_app', 'orgauth_core.audit_log', 'UPDATE') THEN
        RAISE EXCEPTION 'V36 自检失败：audit_log 不应有 UPDATE';
    END IF;
    IF has_table_privilege('orgauth_app', 'orgauth_authz.authz_decision_log', 'UPDATE') THEN
        RAISE EXCEPTION 'V36 自检失败：authz_decision_log 不应有 UPDATE';
    END IF;
    IF has_table_privilege('orgauth_app', 'orgauth_authz.authz_assignment_snapshot', 'UPDATE') THEN
        RAISE EXCEPTION 'V36 自检失败：authz_assignment_snapshot 只增，不应有 UPDATE';
    END IF;
    IF has_table_privilege('orgauth_app', 'orgauth_authz.authz_collection_member_snapshot', 'UPDATE') THEN
        RAISE EXCEPTION 'V36 自检失败：authz_collection_member_snapshot 只增，不应有 UPDATE';
    END IF;

    -- 5.5 D9 门禁：除 org_change_lock 外，任何表都不得有 DELETE/TRUNCATE
    SELECT count(*)
      INTO v_d9_bad
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
       AND c.relkind IN ('r','p')
       AND NOT (n.nspname = 'orgauth_org' AND c.relname = 'org_change_lock')
       AND (has_table_privilege('orgauth_app', c.oid, 'DELETE')
            OR has_table_privilege('orgauth_app', c.oid, 'TRUNCATE'));
    IF v_d9_bad <> 0 THEN
        RAISE EXCEPTION 'V36 自检失败：除 org_change_lock 外仍有 % 张表对 app 开放 DELETE/TRUNCATE', v_d9_bad;
    END IF;

    SELECT has_table_privilege('orgauth_app', 'orgauth_org.org_change_lock', 'DELETE')
      INTO v_whitelist;
    IF NOT v_whitelist THEN
        RAISE EXCEPTION 'V36 自检失败：org_change_lock 的 DELETE 白名单丢失';
    END IF;
END
$do$;
