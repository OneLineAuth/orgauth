-- =============================================================================
-- 运维脚本 · 为指定租户幂等补齐 ADMIN / FUNCTIONAL / VIRTUAL 三个组织视图
--
-- 用途（演示必翻车问题的数据侧修复）：
--   演示租户只有 ADMIN 视图时，前端若把默认视图写成 FUNCTIONAL，会请求
--   `GET /api/v1/org-tree?view_code=FUNCTIONAL` → 400「视图不存在或已停用」。
--   即使前端已改为动态选视图，演示租户也应具备三个视图，才能演示视图切换。
--
-- 本脚本做两件事（同一事务、可重复执行）：
--   1) 幂等 upsert orgauth_org.org_view_definition（ADMIN/FUNCTIONAL/VIRTUAL）；
--   2) 幂等同步 orgauth_authz.authz_org_view_snapshot。
--
-- 为什么必须同步快照：契约 §1 `GET /api/v1/auth/me` 的 views 字段读的是
-- authz 本地快照（TD-007 切读），不跨 schema JOIN org_view_definition。
-- 只补 org 源表不同步快照，前端仍然看不到新视图。
--
-- 执行（建议用 orgauth_migrator；脚本内部 SET LOCAL 租户上下文以通过 FORCE RLS）：
--   psql -h 127.0.0.1 -U orgauth_migrator -d orgauth \
--        -v tenant_id='T-DEMO' -f platform/sql/ops/ensure-org-views.sql
--
-- 幂等：按 (tenant_id, view_code) / (tenant_id, view_id) upsert；重复执行结果一致。
-- =============================================================================

\set ON_ERROR_STOP on

\if :{?tenant_id}
\else
\echo '用法: psql ... -v tenant_id=<tenant_id> -f ensure-org-views.sql'
\quit
\endif

BEGIN;

-- FORCE RLS：先声明本租户上下文，否则既看不到已有视图，也无法通过 WITH CHECK。
SET LOCAL app.current_tenant = :'tenant_id';

-- ---------------------------------------------------------------------------
-- 1. 三个架构视图（view_id 由 tenant_id 派生，保证跨租户不撞主键）
--    allowed_org_natures 受 CHECK 限制：只能取 EMPLOYMENT / VIRTUAL / HYBRID 的子集。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_view_definition
    (view_id, tenant_id, view_code, view_name, allowed_org_natures,
     membership_carrier, participates_in_legal_reporting, is_active,
     created_by, created_at, updated_by, updated_at)
SELECT
    'V-ADMIN-' || upper(substr(md5(:'tenant_id'), 1, 16)),
    :'tenant_id', 'ADMIN', '行政架构',
    '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', TRUE, TRUE,
    'OPS', now(), 'OPS', now()
UNION ALL
SELECT
    'V-FUNCTIONAL-' || upper(substr(md5(:'tenant_id'), 1, 16)),
    :'tenant_id', 'FUNCTIONAL', '管理架构',
    '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', FALSE, TRUE,
    'OPS', now(), 'OPS', now()
UNION ALL
SELECT
    'V-VIRTUAL-' || upper(substr(md5(:'tenant_id'), 1, 16)),
    :'tenant_id', 'VIRTUAL', '虚拟架构',
    '["VIRTUAL","HYBRID"]'::jsonb, 'ORG_MEMBERSHIP', FALSE, TRUE,
    'OPS', now(), 'OPS', now()
ON CONFLICT (tenant_id, view_code) DO UPDATE
    SET view_name                      = EXCLUDED.view_name,
        allowed_org_natures            = EXCLUDED.allowed_org_natures,
        membership_carrier             = EXCLUDED.membership_carrier,
        participates_in_legal_reporting = EXCLUDED.participates_in_legal_reporting,
        is_active                      = TRUE,
        updated_by                     = 'OPS',
        updated_at                     = now();

-- ---------------------------------------------------------------------------
-- 2. 同步 authz 视图快照（等价于 TD-007 回填接口的 views 段）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_org_view_snapshot
    (tenant_id, view_id, view_code, view_name, is_active, source_message_id, synced_at)
SELECT v.tenant_id, v.view_id, v.view_code, v.view_name, v.is_active, NULL, now()
  FROM orgauth_org.org_view_definition v
 WHERE v.tenant_id = :'tenant_id'
ON CONFLICT (tenant_id, view_id) DO UPDATE
    SET view_code  = EXCLUDED.view_code,
        view_name  = EXCLUDED.view_name,
        is_active  = EXCLUDED.is_active,
        synced_at  = now();

-- ---------------------------------------------------------------------------
-- 3. 输出留档：期望恰 3 行（ADMIN/FUNCTIONAL/VIRTUAL）
-- ---------------------------------------------------------------------------
SELECT view_code, view_id, is_active
  FROM orgauth_org.org_view_definition
 WHERE tenant_id = :'tenant_id'
 ORDER BY view_code;

COMMIT;
