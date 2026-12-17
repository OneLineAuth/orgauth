-- =============================================================================
-- Demo seed: console permissions + SYS_ADMIN role (tenant T-DEMO)
--
-- 背景（2026-11-06 联调发现）：
--   控制台自己的页面（组织架构 / 角色权限 / 变更 / 审计）也需要权限点，
--   但此前只注册了业务资源（order），导致登录后 /org 直接 403。
--   平台自身也是一个受管控的资源 —— 这条在架构里没有写，属于设计遗漏。
--
-- 权限码来源：frontend/src/auth/permissions.ts（前端提议，契约 §1 码表尚未冻结，缺口 G-19）
-- ASCII only; idempotent.
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, orgauth_org, orgauth_assign, public;

-- 1) 五个资源类型
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('RT-ORG-DEMO',      'T-DEMO', 'org',      '组织',           '["read","create","update","freeze","dissolve"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-CHANGE-DEMO',   'T-DEMO', 'change',   '组织变更',       '["create","execute"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-ROLE-DEMO',     'T-DEMO', 'role',     '角色',           '["update"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-RES-DEMO',      'T-DEMO', 'resource', '资源目录',       '["register"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-AUDIT-DEMO',    'T-DEMO', 'audit',    '审计日志',       '["read"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (resource_type_id) DO NOTHING;

-- 2) 十个权限点
INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('PM-ORG-READ',      'T-DEMO', 'RT-ORG-DEMO',    'org:read',          '组织-查看',          TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-CREATE',    'T-DEMO', 'RT-ORG-DEMO',    'org:create',        '组织-新建',          TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-UPDATE',    'T-DEMO', 'RT-ORG-DEMO',    'org:update',        '组织-修改',          TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-FREEZE',    'T-DEMO', 'RT-ORG-DEMO',    'org:freeze',        '组织-冻结',          TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-DISSOLVE',  'T-DEMO', 'RT-ORG-DEMO',    'org:dissolve',      '组织-撤销',          TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-CHANGE-CREATE', 'T-DEMO', 'RT-CHANGE-DEMO', 'change:create',     '组织变更-新建',      TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-CHANGE-EXEC',   'T-DEMO', 'RT-CHANGE-DEMO', 'change:execute',    '组织变更-执行',      TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ROLE-UPDATE',   'T-DEMO', 'RT-ROLE-DEMO',   'role:update',       '角色-修改',          TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-RES-REGISTER',  'T-DEMO', 'RT-RES-DEMO',    'resource:register', '资源目录-注册',      TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-AUDIT-READ',    'T-DEMO', 'RT-AUDIT-DEMO',  'audit:read',        '审计日志-查看',      TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (permission_id) DO NOTHING;

-- 3) SYS_ADMIN 角色（GLOBAL：不限制数据范围）
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('ROLE-SYS-ADMIN-DEMO', 'T-DEMO', 'SYS_ADMIN', '系统管理员', 'GLOBAL', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (role_id) DO NOTHING;

-- 4) 把十个权限授予 SYS_ADMIN
INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
SELECT 'RP-ADMIN-' || p.permission_id, 'T-DEMO', 'ROLE-SYS-ADMIN-DEMO', p.permission_id, 'ACTIVE', 1,
       '2026-01-01T00:00:00Z', 'infinity'::timestamptz, now(), 'infinity'::timestamptz,
       'SEED', now(), 'SEED', now()
FROM orgauth_authz.permission p
WHERE p.tenant_id = 'T-DEMO'
  AND p.permission_code IN ('org:read','org:create','org:update','org:freeze','org:dissolve',
                            'change:create','change:execute','role:update','resource:register','audit:read')
ON CONFLICT (role_permission_id, version_no) DO NOTHING;

-- 5) 把 SYS_ADMIN 授予演示人员的主任职
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RA-ADMIN-DEMO', 'T-DEMO', 'ROLE-SYS-ADMIN-DEMO', 'ASSIGNMENT', '376912057481703424', 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity'::timestamptz, now(), 'infinity'::timestamptz,
        'SEED', now(), 'SEED', now())
ON CONFLICT (role_assignment_id, version_no) DO NOTHING;

-- 6) 策略变更 → 版本递增（B8）
UPDATE orgauth_core.tenant SET policy_version = policy_version + 1, updated_by = 'SEED', updated_at = now()
WHERE tenant_id = 'T-DEMO';

SELECT (SELECT count(*) FROM orgauth_authz.permission WHERE tenant_id='T-DEMO') AS permissions,
       (SELECT count(*) FROM orgauth_authz.role_permission WHERE tenant_id='T-DEMO') AS role_permissions,
       (SELECT policy_version FROM orgauth_core.tenant WHERE tenant_id='T-DEMO') AS policy_version;
