-- =============================================================================
-- V26 · 隔离归属父继承：会话级父节点提示（ADR-015 D2 修正）
--
-- 背景（ADR-015 落地遗留点）：
--   org_unit 没有 parent_id，父子关系在 org_hierarchy；服务创建组织时是
--   「先插 org_unit、后 attach 到 org_hierarchy」，所以 V25 的 BEFORE INSERT
--   触发器在插入瞬间只看得到当前父关系（通常还没有），新节点永远落 ROOT。
--
-- 本迁移只做「只增不改」：
--   · 用 CREATE OR REPLACE FUNCTION 重定义 V25 已建的
--     orgauth_org.fn_org_unit_default_isolation_membership()；
--   · 不改 org_unit 任何列，不改 V1–V25 文件内容；
--   · 仍然只有这一个 BEFORE INSERT 触发器写 org_isolation_membership，
--     不新增第二条写入路径。
--
-- 继承优先级（唯一写入路径内的选择顺序）：
--   ① current_setting('app.creating_parent_org_id', true)
--      服务在插入 org_unit 前用 set_config(..., true)（SET LOCAL 语义）传入父节点；
--      有提示则以提示父节点的当前归属为准；提示父节点无当前归属 → 拒绝插入（fail-closed），
--      不回退 ROOT，避免静默落到错误单元。
--   ② org_hierarchy 当前父节点（transaction_to='infinity'，多视图取 depth 最浅）
--   ③ 本租户 ROOT 隔离单元
--
-- 无父 / 无提示时行为与 V25 完全一致；父节点无归属、租户无 ROOT 仍 fail-closed。
-- 幂等：CREATE OR REPLACE FUNCTION / DROP TRIGGER IF EXISTS / REVOKE+GRANT。
-- =============================================================================

SET search_path = orgauth_org, orgauth_core, public;

CREATE OR REPLACE FUNCTION orgauth_org.fn_org_unit_default_isolation_membership()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = orgauth_org, pg_temp
AS $fn$
DECLARE
    v_prev_tenant text;
    v_hint        text;
    v_parent_id   varchar(32);
    v_unit_id     varchar(32);
    v_current     integer;
    v_mid         varchar(32);
    v_version     integer;
BEGIN
    -- 历史/闭合行不产生“当前归属”；当前归属只挂在当前认知行上
    IF NEW.transaction_to <> 'infinity'::timestamptz THEN
        RETURN NEW;
    END IF;

    -- 非法业务区间交给 org_unit 自己的 ck_org_unit_valid_range 报错：
    -- 本触发器若先写归属，会用 ck_oim_valid 抢先覆盖真正的约束名（TemporalRangeTest 依赖该语义）。
    IF NEW.valid_from >= NEW.valid_to THEN
        RETURN NEW;
    END IF;

    v_prev_tenant := current_setting('app.current_tenant', true);
    IF v_prev_tenant IS DISTINCT FROM NEW.tenant_id THEN
        PERFORM set_config('app.current_tenant', NEW.tenant_id, true);
    END IF;

    -- 已有当前归属：新版本行不重复写（唯一写入路径，不做第二份真相）
    SELECT count(*) INTO v_current
      FROM orgauth_org.org_isolation_membership m
     WHERE m.tenant_id = NEW.tenant_id
       AND m.org_unit_id = NEW.org_unit_id
       AND m.transaction_to = 'infinity'::timestamptz;

    IF v_current > 1 THEN
        RAISE EXCEPTION '隔离归属违规：组织节点 % 已有 % 条当前归属（租户 %）',
            NEW.org_unit_id, v_current, NEW.tenant_id
            USING ERRCODE = '23514',
                  HINT = '先修复 org_isolation_membership 的重复当前行，再插入组织版本';
    END IF;

    IF v_current = 1 THEN
        IF v_prev_tenant IS NOT NULL AND v_prev_tenant IS DISTINCT FROM NEW.tenant_id THEN
            PERFORM set_config('app.current_tenant', v_prev_tenant, true);
        END IF;
        RETURN NEW;
    END IF;

    -- ① 会话级提示：服务在“先插 org_unit、后 attach”之间把父节点传进来
    v_hint := nullif(btrim(coalesce(current_setting('app.creating_parent_org_id', true), '')), '');

    IF v_hint IS NOT NULL THEN
        SELECT m.isolation_unit_id INTO v_unit_id
          FROM orgauth_org.org_isolation_membership m
         WHERE m.tenant_id = NEW.tenant_id
           AND m.org_unit_id = v_hint
           AND m.transaction_to = 'infinity'::timestamptz
         LIMIT 1;

        IF v_unit_id IS NULL THEN
            RAISE EXCEPTION '隔离归属无法继承：会话提示的父节点 % 在当前认知下没有归属行（租户 %，新节点 %）',
                v_hint, NEW.tenant_id, NEW.org_unit_id
                USING ERRCODE = '23514',
                      HINT = '先为父节点补当前归属；提示父节点无归属时不会回退 ROOT（fail-closed）';
        END IF;
    ELSE
        -- ② 回退到 org_hierarchy 当前父节点（兼容 attach 先于插入的调用方）
        SELECT h.parent_id INTO v_parent_id
          FROM orgauth_org.org_hierarchy h
         WHERE h.tenant_id = NEW.tenant_id
           AND h.child_id = NEW.org_unit_id
           AND h.parent_id IS NOT NULL
           AND h.transaction_to = 'infinity'::timestamptz
         ORDER BY h.depth ASC, h.view_id ASC
         LIMIT 1;

        IF v_parent_id IS NOT NULL THEN
            SELECT m.isolation_unit_id INTO v_unit_id
              FROM orgauth_org.org_isolation_membership m
             WHERE m.tenant_id = NEW.tenant_id
               AND m.org_unit_id = v_parent_id
               AND m.transaction_to = 'infinity'::timestamptz
             LIMIT 1;

            IF v_unit_id IS NULL THEN
                RAISE EXCEPTION '隔离归属无法继承：组织节点 % 的父节点 % 在当前认知下没有归属行（租户 %）',
                    NEW.org_unit_id, v_parent_id, NEW.tenant_id
                    USING ERRCODE = '23514',
                          HINT = '先为父节点补当前归属，或显式迁移到目标隔离单元';
            END IF;
        ELSE
            -- ③ 无父无提示：继承租户 ROOT
            SELECT u.isolation_unit_id INTO v_unit_id
              FROM orgauth_org.isolation_unit u
             WHERE u.tenant_id = NEW.tenant_id
               AND u.is_root
             LIMIT 1;

            IF v_unit_id IS NULL THEN
                RAISE EXCEPTION '隔离归属无法建立：租户 % 不存在 ROOT 隔离单元，拒绝插入组织节点 %（fail-closed）',
                    NEW.tenant_id, NEW.org_unit_id
                    USING ERRCODE = '23514',
                          HINT = '先执行 V25 回填，或执行 platform/sql/ops/ensure-tenant-root.sql 补 ROOT';
            END IF;
        END IF;
    END IF;

    v_mid := 'OIM-' || substr(md5(NEW.tenant_id || ':' || NEW.org_unit_id), 1, 28);
    SELECT coalesce(max(version_no), 0) + 1 INTO v_version
      FROM orgauth_org.org_isolation_membership m
     WHERE m.membership_id = v_mid;

    INSERT INTO orgauth_org.org_isolation_membership
        (membership_id, tenant_id, org_unit_id, isolation_unit_id,
         version_no, record_status, valid_from, valid_to,
         transaction_from, transaction_to, created_by, updated_by)
    VALUES
        (v_mid, NEW.tenant_id, NEW.org_unit_id, v_unit_id,
         v_version, 'ACTIVE', NEW.valid_from, NEW.valid_to,
         now(), 'infinity'::timestamptz,
         coalesce(nullif(btrim(NEW.created_by), ''), 'SYSTEM'),
         coalesce(nullif(btrim(NEW.created_by), ''), 'SYSTEM'))
    ON CONFLICT DO NOTHING;

    IF v_prev_tenant IS NOT NULL AND v_prev_tenant IS DISTINCT FROM NEW.tenant_id THEN
        PERFORM set_config('app.current_tenant', v_prev_tenant, true);
    END IF;

    RETURN NEW;
END
$fn$;

REVOKE ALL ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership() FROM PUBLIC;
DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_app') THEN
        GRANT EXECUTE ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership() TO orgauth_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_migrator') THEN
        GRANT EXECUTE ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership() TO orgauth_migrator;
    END IF;
END
$do$;

DROP TRIGGER IF EXISTS tg_org_unit_default_isolation ON orgauth_org.org_unit;
CREATE TRIGGER tg_org_unit_default_isolation
    BEFORE INSERT ON orgauth_org.org_unit
    FOR EACH ROW
    EXECUTE FUNCTION orgauth_org.fn_org_unit_default_isolation_membership();

COMMENT ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership()
    IS 'ADR-015 D2：org_unit 当前行插入时自动写入唯一当前归属；父继承优先级=会话提示 app.creating_parent_org_id → org_hierarchy 当前父节点 → 租户 ROOT；父/ROOT 缺失 fail-closed';
