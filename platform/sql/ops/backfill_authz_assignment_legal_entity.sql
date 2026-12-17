-- =============================================================================
-- 运维脚本（一次性）· 回填 orgauth_authz.authz_assignment_snapshot.legal_entity_id
--
-- 依据：V24（只加列，不回填）+ check 契约 v2.0 §2-P5：
--       legal_entity_id = assignment.legal_entity_id，为空才继承 org_unit.legal_entity_id。
--
-- 口径（与快照消费者一一对账，任何一方不得单独改口径）：
--   写入侧（增量）：快照消费者先取事件里的 assignment.legal_entity_id；为空时回退取
--                   org_unit 当前行（valid_to 与 transaction_to 均为 infinity）的法人，
--                   物化后写入快照列（AuthzSnapshotConsumerTx）。
--   回填侧（本脚本）：同口径 COALESCE(assignment.legal_entity_id, org_unit 当前行法人)；
--                   org_unit 必须带双时点谓词，只取当前行，避免多版本行把结果放大。
--
-- 不覆盖原则：
--   本脚本与内部全量回填都只补"快照现值 IS NULL"的行，写入值为
--   COALESCE(快照现值, 源口径值)。已有非空值一律保留，不得被源表的 NULL 或另一口径覆盖。
--
-- RLS 与执行权限：
--   本脚本开头显式 `SET row_security = off`，因此**必须由超级用户（或具备 BYPASSRLS 的
--   运维角色）执行**。否则 RLS 会把回填与对账都限制在 app.current_tenant 可见范围内，
--   对账查询会因看不到行而恒为 0，产生"断言通过但实际未回填"的假象。
--
-- 约束：
--   · 幂等：只更新"快照为 NULL 且源口径非 NULL"的行，重复执行结果一致；
--   · 不改 synced_at：那是"事件投影同步时间"，回填不是投影，改它会让对账误判新鲜度；
--   · 不物理删除、不改任何列的类型/可空性（V24 已定：列可空，历史行语义 = 未采集）。
--
-- 执行建议：低峰期、单事务执行。若某租户快照行数超过约 500 万，按下面的"分段模板"人工分批。
-- 执行人：DBA ｜ 执行后必须跑本文件末尾的"对账"节并留存输出。
-- =============================================================================

\set ON_ERROR_STOP on

-- 需超级用户 / BYPASSRLS 角色执行：关掉 RLS 后回填与对账才能看到全量行。
SET row_security = off;

-- -----------------------------------------------------------------------------
-- 1. 回填（按租户循环；只补快照 NULL 且源口径非 NULL 的行）
-- -----------------------------------------------------------------------------
DO $backfill$
DECLARE
    v_tenant RECORD;
    v_rows   INT;
BEGIN
    FOR v_tenant IN
        SELECT tenant_id FROM orgauth_core.tenant WHERE is_active ORDER BY tenant_id
    LOOP
        -- 保留租户上下文，便于审计与排障；row_security 已在文件级关闭。
        PERFORM set_config('app.current_tenant', v_tenant.tenant_id, true);

        UPDATE orgauth_authz.authz_assignment_snapshot s
           SET legal_entity_id = COALESCE(s.legal_entity_id, src.legal_entity_id)
          FROM (
                SELECT a.assignment_id,
                       a.version_no,
                       COALESCE(a.legal_entity_id, o.legal_entity_id) AS legal_entity_id
                  FROM orgauth_assign.assignment a
                  LEFT JOIN orgauth_org.org_unit o
                         ON o.tenant_id = a.tenant_id
                        AND o.org_unit_id = a.org_unit_id
                        -- 双时点谓词：只取当前认知/当前业务行，避免多版本放大与取到历史法人。
                        AND o.valid_to = 'infinity'::timestamptz
                        AND o.transaction_to = 'infinity'::timestamptz
                 WHERE a.tenant_id = v_tenant.tenant_id
               ) src
         WHERE s.tenant_id = v_tenant.tenant_id
           AND s.assignment_id = src.assignment_id
           AND s.version_no = src.version_no
           -- 不覆盖：已有非空值不动；只补 NULL。
           AND s.legal_entity_id IS NULL
           AND src.legal_entity_id IS NOT NULL;

        GET DIAGNOSTICS v_rows = ROW_COUNT;
        RAISE NOTICE '回填完成 tenant=% rows=%', v_tenant.tenant_id, v_rows;
    END LOOP;
END
$backfill$;

-- 分段模板（仅当单租户数据量过大时使用；把 :tenant 与 version_no 区间替换后反复执行）：
--   SELECT set_config('app.current_tenant', :'tenant', true);
--   UPDATE orgauth_authz.authz_assignment_snapshot s
--      SET legal_entity_id = COALESCE(s.legal_entity_id, src.legal_entity_id)
--     FROM (SELECT a.assignment_id, a.version_no,
--                  COALESCE(a.legal_entity_id, o.legal_entity_id) AS legal_entity_id
--             FROM orgauth_assign.assignment a
--             LEFT JOIN orgauth_org.org_unit o
--                    ON o.tenant_id = a.tenant_id
--                   AND o.org_unit_id = a.org_unit_id
--                   AND o.valid_to = 'infinity'::timestamptz
--                   AND o.transaction_to = 'infinity'::timestamptz
--            WHERE a.tenant_id = :'tenant'
--              AND a.version_no BETWEEN :v_from AND :v_to) src
--    WHERE s.tenant_id = :'tenant'
--      AND s.assignment_id = src.assignment_id
--      AND s.version_no = src.version_no
--      AND s.legal_entity_id IS NULL
--      AND src.legal_entity_id IS NOT NULL;

-- -----------------------------------------------------------------------------
-- 2. 对账（必须在显式 SET row_security = off 之后计算；任一断言 ≠0 即视为未完成）
-- -----------------------------------------------------------------------------
RESET app.current_tenant;
-- 对账前再次显式关闭 RLS：防止连接池/前序 SET LOCAL 残留导致计数恒 0（旧缺陷）。
SET row_security = off;

-- ① 与源口径不一致的行数（期望 0）
--    源口径 = COALESCE(assignment.legal_entity_id, org_unit 当前行法人)；
--    org_unit 带双时点谓词，避免多版本行造成基数放大。
SELECT '① 与 COALESCE(assignment, org_unit 当前行) 口径不一致的行数' AS 检查项,
       count(*)::text AS 实际值,
       '0' AS 期望值
  FROM orgauth_authz.authz_assignment_snapshot s
  JOIN orgauth_assign.assignment a
    ON a.tenant_id = s.tenant_id
   AND a.assignment_id = s.assignment_id
   AND a.version_no = s.version_no
  LEFT JOIN orgauth_org.org_unit o
    ON o.tenant_id = a.tenant_id
   AND o.org_unit_id = a.org_unit_id
   AND o.valid_to = 'infinity'::timestamptz
   AND o.transaction_to = 'infinity'::timestamptz
 WHERE s.legal_entity_id IS DISTINCT FROM COALESCE(a.legal_entity_id, o.legal_entity_id);

-- ② 源表本身有法人、快照仍为 NULL 的行数（期望 0；不为 0 说明回填漏行）
SELECT '② 源表有法人但快照仍 NULL 的行数' AS 检查项,
       count(*)::text AS 实际值,
       '0' AS 期望值
  FROM orgauth_authz.authz_assignment_snapshot s
  JOIN orgauth_assign.assignment a
    ON a.tenant_id = s.tenant_id
   AND a.assignment_id = s.assignment_id
   AND a.version_no = s.version_no
  LEFT JOIN orgauth_org.org_unit o
    ON o.tenant_id = a.tenant_id
   AND o.org_unit_id = a.org_unit_id
   AND o.valid_to = 'infinity'::timestamptz
   AND o.transaction_to = 'infinity'::timestamptz
 WHERE s.legal_entity_id IS NULL
   AND COALESCE(a.legal_entity_id, o.legal_entity_id) IS NOT NULL;

-- ③ 快照里有、源表已无对应版本的行（孤儿；展示项，来源为历史回滚/清理，需人工判定）
SELECT '③ 源表无对应版本的孤儿快照行数（展示项）' AS 检查项,
       count(*)::text AS 实际值,
       '仅展示' AS 期望值
  FROM orgauth_authz.authz_assignment_snapshot s
  WHERE NOT EXISTS (
        SELECT 1 FROM orgauth_assign.assignment a
         WHERE a.tenant_id = s.tenant_id
           AND a.assignment_id = s.assignment_id
           AND a.version_no = s.version_no);

-- ④ 空值率断言（期望 0）：快照 legal_entity_id 为 NULL 的行数必须为 0。
SELECT '④ 快照 legal_entity_id 空值行数（空值率 = 0）' AS 检查项,
       count(*) FILTER (WHERE legal_entity_id IS NULL)::text AS 实际值,
       '0' AS 期望值
  FROM orgauth_authz.authz_assignment_snapshot;

-- ⑤ 硬断言：口径不一致行数 = 0 且 空值行数 = 0，否则脚本以异常退出（不能只看一眼结果就宣称完成）。
DO $assert$
DECLARE
    v_mismatch BIGINT;
    v_null     BIGINT;
BEGIN
    SELECT count(*) INTO v_mismatch
      FROM orgauth_authz.authz_assignment_snapshot s
      JOIN orgauth_assign.assignment a
        ON a.tenant_id = s.tenant_id
       AND a.assignment_id = s.assignment_id
       AND a.version_no = s.version_no
      LEFT JOIN orgauth_org.org_unit o
        ON o.tenant_id = a.tenant_id
       AND o.org_unit_id = a.org_unit_id
       AND o.valid_to = 'infinity'::timestamptz
       AND o.transaction_to = 'infinity'::timestamptz
     WHERE s.legal_entity_id IS DISTINCT FROM COALESCE(a.legal_entity_id, o.legal_entity_id);

    IF v_mismatch <> 0 THEN
        RAISE EXCEPTION '对账失败：与源口径不一致行数 = %（期望 0）', v_mismatch;
    END IF;

    SELECT count(*) FILTER (WHERE legal_entity_id IS NULL) INTO v_null
      FROM orgauth_authz.authz_assignment_snapshot;

    IF v_null <> 0 THEN
        RAISE EXCEPTION '对账失败：legal_entity_id 空值行数 = %（期望 0，空值率必须为 0）', v_null;
    END IF;

    RAISE NOTICE '对账通过：口径不一致行数 = 0，legal_entity_id 空值率 = 0';
END
$assert$;
