-- =============================================================================
-- 演示数据重置（tenant T-DEMO）
--
-- 用途：把演示环境恢复到**干净、自洽**的状态，供端到端验收使用。
-- 为什么需要它：开发过程中反复测试会留下不自洽的历史行
--   （未来生效的 PLANNED 版本 + 已闭合的旧版本，导致"当前版本"为空、
--     合并执行时报 CAS 失败）。每次手工清理既慢又容易漏。
--
-- 用法（在 platform/sql 目录下执行）：
--   psql -h localhost -d orgauth -U postgres -f demo-reset.sql
--
-- 注意：
--   1. 这是**演示数据**脚本，不在 V1..V10 迁移链里，不要放进 run-all.ps1
--   2. 会物理删除 T-DEMO 的组织/任职/权限数据。其他租户不受影响
--   3. RBAC 相关数据复用既有种子脚本（\i 引入），避免三处维护同一份权限表
--   4. 启用每日自动重置时，请同时设置 ORGAUTH_BRAND_DEMO_NOTICE（登录页提示
--      “数据每天 03:00 重置、请勿录入真实数据”）；安装说明见
--      platform/scripts/demo-reset/README.md
-- =============================================================================

SET search_path = orgauth_org, orgauth_assign, orgauth_authz, orgauth_core, public;

BEGIN;

-- ---------------------------------------------------------------------------
-- 1. 清理（顺序：先删引用方，再删被引用方）
-- ---------------------------------------------------------------------------
DELETE FROM orgauth_org.org_change_impact_item WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_change_mapping     WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_change_lock        WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_change_event       WHERE tenant_id = 'T-DEMO';

DELETE FROM orgauth_authz.role_assignment      WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.role_scope_policy    WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.role_permission      WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.scope_policy         WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.role                 WHERE tenant_id = 'T-DEMO';

DELETE FROM orgauth_assign.reporting_relationship WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_assign.assignment             WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_assign.org_membership         WHERE tenant_id = 'T-DEMO';

DELETE FROM orgauth_org.org_hierarchy          WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_unit               WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.position               WHERE tenant_id = 'T-DEMO';

-- 权限目录也重置，让 demo-seed 脚本可以从零插入
DELETE FROM orgauth_authz.permission           WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.resource_type        WHERE tenant_id = 'T-DEMO';

-- 人员档案保留（可复用），但确保存在
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('P-DEMO-001', 'T-DEMO', 'PC-DEMO-001', 'PERSON', '演示人员', TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (party_id) DO UPDATE SET name = EXCLUDED.name, updated_at = now();

-- ---------------------------------------------------------------------------
-- 2. 组织单元：三个部门，各一个版本，全部当前有效
--    valid_from 统一取 2026-01-01，避免"时点落在组织建立之前"的困惑
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_unit
    (org_unit_id, tenant_id, org_code, org_name, org_nature, legal_entity_id,
     lifecycle_status, ext, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('376908495238336512', 'T-DEMO', 'OU-DEMO-1', '演示部门（改名后）', 'EMPLOYMENT', NULL,
     'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('376913914413322240', 'T-DEMO', 'OU-DEMO-A', '子部门A', 'EMPLOYMENT', NULL,
     'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('376913914836946944', 'T-DEMO', 'OU-DEMO-B', '子部门B', 'EMPLOYMENT', NULL,
     'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

-- ---------------------------------------------------------------------------
-- 3. 层级树（ADR-009：ltree 的 label 用 org_unit_id）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_hierarchy
    (hierarchy_id, tenant_id, view_id, parent_id, child_id, path, depth,
     record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
SELECT v.hierarchy_id, v.tenant_id, v.view_id, v.parent_id, v.child_id,
       v.path::ltree, v.depth, 'ACTIVE', 1,
       '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()
FROM (
    SELECT 'H-DEMO-1' AS hierarchy_id, 'T-DEMO' AS tenant_id,
           (SELECT view_id FROM orgauth_org.org_view_definition
             WHERE tenant_id = 'T-DEMO' AND view_code = 'ADMIN') AS view_id,
           NULL::varchar AS parent_id, '376908495238336512' AS child_id,
           '376908495238336512' AS path, 1 AS depth
    UNION ALL
    SELECT 'H-DEMO-A', 'T-DEMO',
           (SELECT view_id FROM orgauth_org.org_view_definition
             WHERE tenant_id = 'T-DEMO' AND view_code = 'ADMIN'),
           '376908495238336512', '376913914413322240',
           '376908495238336512.376913914413322240', 2
    UNION ALL
    SELECT 'H-DEMO-B', 'T-DEMO',
           (SELECT view_id FROM orgauth_org.org_view_definition
             WHERE tenant_id = 'T-DEMO' AND view_code = 'ADMIN'),
           '376908495238336512', '376913914836946944',
           '376908495238336512.376913914836946944', 2
) v;

-- ---------------------------------------------------------------------------
-- 4. 任职：P-DEMO-001 在根部门的主任职
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, position_id, org_nature, legal_entity_id,
     is_primary, assignment_type, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('376912057481703424', 'T-DEMO', 'P-DEMO-001', '376908495238336512', NULL, 'EMPLOYMENT', NULL,
     TRUE, 'PRIMARY', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

-- 策略版本回到 1（后续每次授权/变更都会递增）
UPDATE orgauth_core.tenant SET policy_version = 1, updated_at = now() WHERE tenant_id = 'T-DEMO';

COMMIT;

-- ---------------------------------------------------------------------------
-- 5. RBAC 种子（复用既有脚本，避免同一份权限表在三处维护）
-- ---------------------------------------------------------------------------
\echo '[demo-reset] 载入 RBAC 与平台权限种子...'
-- 用 \ir（相对脚本所在目录），本脚本才能从任意工作目录执行；\i 是按进程 CWD 解析的
\ir demo-seed-rbac.sql
\ir demo-seed-console-perms.sql

-- 种子里的每一次授权都会递增 policy_version（B8 的规则），
-- 但作为**重置基线**，版本号必须是确定的 1，否则"重跑后版本号漂移"会让断言失效。
UPDATE orgauth_core.tenant SET policy_version = 1, updated_at = now() WHERE tenant_id = 'T-DEMO';

\echo '[demo-reset] 完成。期望：3 个组织节点、1 条任职、2 个角色、11 个权限点（order:delete + 10 个平台权限）、policy_version=1。'
