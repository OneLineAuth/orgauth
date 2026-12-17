-- =============================================================================
-- 场景示例数据（可重复执行）：分管多部门 / 分级管理员 / 矩阵视图
-- 只新增 角色、范围策略、授权，不新增 组织/人员/岗位，保持 demo 基线 30/14/8。
-- 授权载体只用 ASSIGNMENT / POSITION（schema 只允许这三种）。
-- =============================================================================
BEGIN;

-- ---------- 角色 ----------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ROLE-BIZ-ANALYST',  'T-DEMO', 'BIZ_ANALYST',  '经营分析（只读）', 'ORG', TRUE, 'SCENARIO', now(), 'SCENARIO', now()),
    ('ROLE-REPORT-ADMIN', 'T-DEMO', 'REPORT_ADMIN', '报表分级管理员',   'ORG', TRUE, 'SCENARIO', now(), 'SCENARIO', now())
ON CONFLICT (tenant_id, role_code) DO UPDATE SET role_name = EXCLUDED.role_name, is_active = TRUE;

-- ---------- 场景一：分管 电厂A / 电厂B / 集团研发部 ----------
INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value,
     view_id, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('SP-SC-PLANTA',   'T-DEMO', '分管-电厂A',    'ORG_TREE', '{"org_unit_id":"OU-PLANTA"}'::jsonb,    'V-ADMIN-DEMO', TRUE, 'SCENARIO', now(), 'SCENARIO', now()),
    ('SP-SC-PLANTB',   'T-DEMO', '分管-电厂B',    'ORG_TREE', '{"org_unit_id":"OU-PLANTB"}'::jsonb,    'V-ADMIN-DEMO', TRUE, 'SCENARIO', now(), 'SCENARIO', now()),
    ('SP-SC-GROUP-RD', 'T-DEMO', '分管-集团研发部', 'ORG_TREE', '{"org_unit_id":"OU-GROUP-RD"}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SCENARIO', now(), 'SCENARIO', now()),
    -- 场景二：分级管理员（上限 + 自定义）
    ('SP-SC-ADMIN-CEILING', 'T-DEMO', '分级管理员上限-集团本部', 'ORG_TREE', '{"org_unit_id":"OU-GROUP"}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SCENARIO', now(), 'SCENARIO', now()),
    ('SP-SC-ADMIN-CUSTOM',  'T-DEMO', '分级管理员自定义-电厂A',  'ORG_TREE', '{"org_unit_id":"OU-PLANTA"}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SCENARIO', now(), 'SCENARIO', now()),
    -- 场景三：矩阵视图（管理架构下的新能源公司）
    ('SP-SC-FUNC-NEWE', 'T-DEMO', '职能视图-新能源公司', 'ORG_TREE', '{"org_unit_id":"OU-NEWENERGY"}'::jsonb, 'V-FUNCTIONAL-DEMO', TRUE, 'SCENARIO', now(), 'SCENARIO', now())
ON CONFLICT (policy_id) DO UPDATE
    SET scope_rule_value = EXCLUDED.scope_rule_value, view_id = EXCLUDED.view_id, is_active = TRUE;

-- ---------- 角色 ↔ 策略 ----------
INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
     record_status, version_no, valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RSP-SC-A', 'T-DEMO', 'ROLE-BIZ-ANALYST', 'SP-SC-PLANTA',   NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now()),
    ('RSP-SC-B', 'T-DEMO', 'ROLE-BIZ-ANALYST', 'SP-SC-PLANTB',   NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now()),
    ('RSP-SC-C', 'T-DEMO', 'ROLE-BIZ-ANALYST', 'SP-SC-GROUP-RD', NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now()),
    ('RSP-SC-ADMIN-1', 'T-DEMO', 'ROLE-REPORT-ADMIN', 'SP-SC-ADMIN-CEILING', NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now()),
    ('RSP-SC-ADMIN-2', 'T-DEMO', 'ROLE-REPORT-ADMIN', 'SP-SC-ADMIN-CUSTOM',  NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now()),
    ('RSP-SC-FUNC-1',  'T-DEMO', 'ROLE-SECTOR-LEAD', 'SP-SC-FUNC-NEWE', NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now())
ON CONFLICT DO NOTHING;

-- ---------- 授权：按 ASSIGNMENT 载体（挂在任职上，符合"权限挂岗位"原则） ----------
-- 场景一：把 经营分析 授给「集团燃料部-燃料部主任」任职（张伟的另一条任职）
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id, time_window,
     record_status, version_no, valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
SELECT 'RA-SC-BIZ', 'T-DEMO', 'ROLE-BIZ-ANALYST', 'ASSIGNMENT', a.assignment_id, NULL,
       'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now()
  FROM orgauth_assign.assignment a
 WHERE a.tenant_id = 'T-DEMO' AND a.assignment_id = 'ASG-ZW-FUEL-DIR'
ON CONFLICT DO NOTHING;

-- 场景二：把 报表分级管理员 授给「集团审计部」的任职（若有）
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id, time_window,
     record_status, version_no, valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
SELECT 'RA-SC-RPT', 'T-DEMO', 'ROLE-REPORT-ADMIN', 'ASSIGNMENT', a.assignment_id, NULL,
       'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SCENARIO', now(), 'SCENARIO', now()
  FROM orgauth_assign.assignment a
 WHERE a.tenant_id = 'T-DEMO' AND a.party_id = 'PC-LIULI'
 LIMIT 1
ON CONFLICT DO NOTHING;

COMMIT;

SELECT 'policies' AS kind, count(*) FROM orgauth_authz.scope_policy
 WHERE tenant_id='T-DEMO' AND policy_id LIKE 'SP-SC-%'
UNION ALL
SELECT 'assignments', count(*) FROM orgauth_authz.role_assignment
 WHERE tenant_id='T-DEMO' AND role_assignment_id LIKE 'RA-SC-%';
