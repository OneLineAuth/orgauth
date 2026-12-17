-- =============================================================================
-- Demo RBAC seed for /check smoke test (tenant T-DEMO)
-- ASCII only on purpose: keeps psql/client-encoding issues out of the picture.
-- Idempotent: ON CONFLICT DO NOTHING everywhere.
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, orgauth_org, orgauth_assign, public;

-- 1) resource type: order
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('RT-ORDER-DEMO', 'T-DEMO', 'order', '订单', '["create","read","update","delete"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (resource_type_id) DO NOTHING;

-- 2) permission: order:delete
INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('PM-ORDER-DELETE-DEMO', 'T-DEMO', 'RT-ORDER-DEMO', 'order:delete', '订单-删除', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (permission_id) DO NOTHING;

-- 3) role: DEPT_MANAGER (scope_type = ORG, so it needs an explicit scope policy)
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('ROLE-DEPT-MGR-DEMO', 'T-DEMO', 'DEPT_MANAGER', '部门经理', 'ORG', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (role_id) DO NOTHING;

-- 4) role_permission (temporal row)
INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RP-DEMO-1', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO', 'PM-ORDER-DELETE-DEMO', 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT (role_permission_id, version_no) DO NOTHING;

-- 5) scope policy: ORG_TREE on the demo root org, in view ADMIN
INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value, view_id, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('SP-ORG-DEMO', 'T-DEMO', 'Org subtree of demo root', 'ORG_TREE',
        jsonb_build_object('org_unit_id', '376908495238336512'), 'V-ADMIN-DEMO', TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (policy_id) DO NOTHING;

-- 6) role_scope_policy (applies to all permissions of the role: permission_id = NULL)
INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RSP-DEMO-1', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO', 'SP-ORG-DEMO', NULL, 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT (role_scope_policy_id, version_no) DO NOTHING;

-- 7) role_assignment on the person's PRIMARY assignment (carrier = assignment_id)
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RA-DEMO-1', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO', 'ASSIGNMENT', '376912057481703424', 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT (role_assignment_id, version_no) DO NOTHING;

SELECT 'seed done' AS result,
       (SELECT count(*) FROM orgauth_authz.role_assignment WHERE tenant_id = 'T-DEMO') AS role_assignments;
