-- =============================================================================
-- 修复历史脏数据：org_hierarchy 无挂载的孤立部门
--
-- 背景（2026-11-19）：
--   POST /api/v1/org-units 早期只写 org_unit、不写 org_hierarchy。结果是
--   "部门创建成功，但任何视图树都查不到"（实测 DEPT-496228 挂载行数 = 0）。
--   代码已在同一事务内补写层级行；本脚本负责把历史遗留的孤立刻补挂。
--
-- 规则（写死在这里，避免每次手工判断）：
--   1) 只处理 orgauth_org.org_unit 中 transaction_to = 'infinity' 的当前版本；
--   2) 只处理"在 org_hierarchy 中没有任何版本记录"的节点（真正孤立）；
--   3) 统一补挂到该租户 ADMIN 视图的根下：parent_id = NULL、depth = 1、
--      path = org_unit_id；valid_from 取该 org_unit 版本的 valid_from；
--   4) 已存在任意层级行的节点一律跳过 —— 脚本可反复执行（幂等）；
--   5) 若某租户没有启用的 ADMIN 视图，跳过该租户并 NOTICE，不擅自建视图；
--   6) 已撤销（DISSOLVED）的节点也会补挂：它在树查询里被 lifecycle 条件过滤，
--      补挂不会让它"复活"，只是让挂载数据完整、历史路径可追溯。
--
-- 执行（本机示例）：
--   psql -h 127.0.0.1 -U orgauth_migrator -d orgauth -f repair-orphan-org-hierarchy.sql
--
-- 先看清单不改数据：把下面 DO 块里的 INSERT 注释掉，只跑第一个 SELECT。
-- =============================================================================

\set ON_ERROR_STOP on

BEGIN;

-- 1) 修复前清单（逐租户设置 RLS 上下文后打印，便于人工核对）
--    不能直接 SELECT：org_unit 启用了 FORCE RLS，未设置 app.current_tenant 时查不到任何行。
DO $$
DECLARE
    t RECORD;
    o RECORD;
    n INTEGER;
BEGIN
    FOR t IN SELECT tenant_id FROM orgauth_core.tenant ORDER BY tenant_id LOOP
        PERFORM set_config('app.current_tenant', t.tenant_id, true);
        n := 0;
        FOR o IN
            SELECT u.org_unit_id, u.org_code, u.org_name, u.lifecycle_status, u.valid_from
            FROM orgauth_org.org_unit u
            WHERE u.transaction_to = 'infinity'
              AND NOT EXISTS (
                  SELECT 1 FROM orgauth_org.org_hierarchy h
                  WHERE h.tenant_id = u.tenant_id
                    AND h.child_id = u.org_unit_id
              )
            ORDER BY u.org_code
        LOOP
            RAISE NOTICE '孤立部门：租户=% id=% code=% name=% status=% valid_from=%',
                t.tenant_id, o.org_unit_id, o.org_code, o.org_name, o.lifecycle_status, o.valid_from;
            n := n + 1;
        END LOOP;
        IF n = 0 THEN
            RAISE NOTICE '租户 %：无孤立部门', t.tenant_id;
        ELSE
            RAISE NOTICE '租户 %：共 % 个孤立部门（将补挂到 ADMIN 根）', t.tenant_id, n;
        END IF;
    END LOOP;
END $$;

-- 2) 逐租户设置 RLS 上下文后补挂（org_unit / org_hierarchy 都启用了 FORCE RLS）
DO $$
DECLARE
    t RECORD;
    v_view_id VARCHAR(32);
    inserted_count INTEGER;
BEGIN
    FOR t IN SELECT tenant_id FROM orgauth_core.tenant ORDER BY tenant_id LOOP
        PERFORM set_config('app.current_tenant', t.tenant_id, true);

        SELECT view_id INTO v_view_id
        FROM orgauth_org.org_view_definition
        WHERE tenant_id = t.tenant_id
          AND view_code = 'ADMIN'
          AND is_active = TRUE
        LIMIT 1;

        IF v_view_id IS NULL THEN
            RAISE NOTICE '租户 % 没有启用的 ADMIN 视图，跳过（未补挂任何节点）', t.tenant_id;
            CONTINUE;
        END IF;

        INSERT INTO orgauth_org.org_hierarchy (
            hierarchy_id, tenant_id, version_no, view_id, parent_id, child_id,
            path, depth, record_status,
            valid_from, valid_to, transaction_from, transaction_to,
            created_by, created_at, updated_by, updated_at
        )
        SELECT
            'HFIX' || substr(md5(u.tenant_id || ':' || u.org_unit_id), 1, 28),
            u.tenant_id, 1, v_view_id, NULL, u.org_unit_id,
            CAST(u.org_unit_id AS ltree), 1, 'ACTIVE',
            u.valid_from, 'infinity', now(), 'infinity',
            'SYSTEM', now(), 'SYSTEM', now()
        FROM orgauth_org.org_unit u
        WHERE u.tenant_id = t.tenant_id
          AND u.transaction_to = 'infinity'
          AND NOT EXISTS (
              SELECT 1 FROM orgauth_org.org_hierarchy h
              WHERE h.tenant_id = u.tenant_id
                AND h.child_id = u.org_unit_id
          )
        ON CONFLICT DO NOTHING;

        GET DIAGNOSTICS inserted_count = ROW_COUNT;
        RAISE NOTICE '租户 %：补挂 % 个孤立部门到 ADMIN 视图根（view_id=%）',
            t.tenant_id, inserted_count, v_view_id;
    END LOOP;
END $$;

-- 3) 修复后校验：当前版本中仍未挂载的部门数必须为 0
SELECT count(*) AS remaining_orphans
FROM orgauth_org.org_unit u
WHERE u.transaction_to = 'infinity'
  AND NOT EXISTS (
      SELECT 1 FROM orgauth_org.org_hierarchy h
      WHERE h.tenant_id = u.tenant_id
        AND h.child_id = u.org_unit_id
  );

COMMIT;
