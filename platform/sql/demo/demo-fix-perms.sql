-- =============================================================================
-- OrgAuth· 演示库权限码补丁（示例集团 / T-DEMO）
--
-- 背景（用户可见缺陷）：
--   orgauth_authz.permission 只有 9 条（audit:read / order:* / org:create,read,update /
--   role:update），缺 change:create、change:execute、resource:register、org:freeze、
--   org:dissolve。前端按钮的权限码来自 /auth/me 的 permissions，缺码的表现就是
--   「+ 新建资源」永远灰、组织变更无权限，tooltip 提示「缺少权限 resource:register」。
--
-- 本脚本做什么（只补权限与授予，不动业务数据）：
--   1. 资源类型：新增 change（组织变更）/ resource（资源目录）；
--      并把 org 的 action_list 补成 read/create/update/freeze/dissolve；
--   2. 权限点：org:freeze、org:dissolve、change:create、change:execute、resource:register；
--   3. 授予：GROUP_ADMIN 全部 5 个；
--            PLANT_MANAGER 只给 change:create + org:freeze（本厂可用）；
--            AUDITOR 只读，不加任何写权限；
--   4. 事务内自检：5 个码必须挂在正确资源上、GROUP_ADMIN 必须全授。
--
-- 幂等：全部 INSERT ... ON CONFLICT DO UPDATE / DO NOTHING；可重复执行。
-- 用法：
--   psql -h 127.0.0.1 -U postgres -d orgauth -v ON_ERROR_STOP=1 \
--        -f platform/sql/demo/demo-fix-perms.sql
-- =============================================================================

SET search_path = orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, public;

BEGIN;

SET LOCAL app.current_tenant = 'T-DEMO';

-- ---------------------------------------------------------------------------
-- 1. 资源类型（权限码 = resource_code:action_code，资源不存在则权限挂不上）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list,
     is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('RT-ORG',      'T-DEMO', 'org',      '组织',
     '["read","create","update","freeze","dissolve"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-CHANGE',   'T-DEMO', 'change',   '组织变更',
     '["create","execute"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-RESOURCE', 'T-DEMO', 'resource', '资源目录',
     '["register"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, resource_code) DO UPDATE
    SET resource_name = EXCLUDED.resource_name,
        action_list   = EXCLUDED.action_list,
        is_active     = TRUE,
        updated_by    = 'SEED',
        updated_at    = now();

-- ---------------------------------------------------------------------------
-- 2. 权限点（挂到各自资源上）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name,
     is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('PM-ORG-FREEZE',     'T-DEMO', 'RT-ORG',      'org:freeze',        '组织-冻结',     TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-DISSOLVE',   'T-DEMO', 'RT-ORG',      'org:dissolve',      '组织-撤销',     TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-CHANGE-CREATE',  'T-DEMO', 'RT-CHANGE',   'change:create',     '组织变更-新建', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-CHANGE-EXECUTE', 'T-DEMO', 'RT-CHANGE',   'change:execute',    '组织变更-执行', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-RES-REGISTER',   'T-DEMO', 'RT-RESOURCE', 'resource:register', '资源目录-注册', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, permission_code) DO UPDATE
    SET resource_type_id = EXCLUDED.resource_type_id,
        permission_name  = EXCLUDED.permission_name,
        is_active        = TRUE,
        updated_by       = 'SEED',
        updated_at       = now();

-- ---------------------------------------------------------------------------
-- 3. 角色授予
--    GROUP_ADMIN   ：5 个全给（全域角色）
--    PLANT_MANAGER ：change:create + org:freeze（本厂可用）
--    AUDITOR       ：只读，不写任何新权限
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-GA-ORG-FREEZE',     'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORG-FREEZE',     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORG-DISSOLVE',   'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORG-DISSOLVE',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-CHANGE-CREATE',  'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-CHANGE-CREATE',  'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-CHANGE-EXECUTE', 'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-CHANGE-EXECUTE', 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-RES-REGISTER',   'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-RES-REGISTER',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-PM-CHANGE-CREATE',  'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-CHANGE-CREATE',  'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-PM-ORG-FREEZE',     'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-ORG-FREEZE',     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT (role_permission_id, version_no) DO UPDATE
    SET role_id        = EXCLUDED.role_id,
        permission_id  = EXCLUDED.permission_id,
        record_status  = 'ACTIVE',
        valid_from     = EXCLUDED.valid_from,
        valid_to       = 'infinity',
        transaction_to = 'infinity',
        updated_by     = 'SEED',
        updated_at     = now();

-- ---------------------------------------------------------------------------
-- 4. 事务内自检：码表与授予不对就让脚本失败（不要留个"按钮还是灰"的库）
-- ---------------------------------------------------------------------------
DO $do$
BEGIN
    IF (
        SELECT count(*)
          FROM orgauth_authz.permission p
          JOIN orgauth_authz.resource_type rt
            ON rt.tenant_id = p.tenant_id AND rt.resource_type_id = p.resource_type_id
         WHERE p.tenant_id = 'T-DEMO'
           AND p.is_active
           AND (p.permission_code, rt.resource_code) IN (
                ('change:create',    'change'),
                ('change:execute',   'change'),
                ('resource:register','resource'),
                ('org:freeze',       'org'),
                ('org:dissolve',     'org'))
    ) <> 5 THEN
        RAISE EXCEPTION '补丁自检失败：5 个新权限码未全部挂在正确资源上';
    END IF;

    IF (
        SELECT count(DISTINCT p.permission_code)
          FROM orgauth_authz.role r
          JOIN orgauth_authz.role_permission rp
            ON rp.tenant_id = r.tenant_id AND rp.role_id = r.role_id
           AND rp.transaction_to = 'infinity'::timestamptz
           AND rp.valid_to = 'infinity'::timestamptz
          JOIN orgauth_authz.permission p
            ON p.tenant_id = rp.tenant_id AND p.permission_id = rp.permission_id AND p.is_active
         WHERE r.tenant_id = 'T-DEMO'
           AND r.role_code = 'GROUP_ADMIN'
           AND p.permission_code IN ('change:create', 'change:execute', 'resource:register',
                                     'org:freeze', 'org:dissolve')
    ) <> 5 THEN
        RAISE EXCEPTION '补丁自检失败：GROUP_ADMIN 未授予全部 5 个新权限码';
    END IF;

    IF (
        SELECT count(DISTINCT p.permission_code)
          FROM orgauth_authz.role r
          JOIN orgauth_authz.role_permission rp
            ON rp.tenant_id = r.tenant_id AND rp.role_id = r.role_id
           AND rp.transaction_to = 'infinity'::timestamptz
           AND rp.valid_to = 'infinity'::timestamptz
          JOIN orgauth_authz.permission p
            ON p.tenant_id = rp.tenant_id AND p.permission_id = rp.permission_id AND p.is_active
         WHERE r.tenant_id = 'T-DEMO'
           AND r.role_code = 'PLANT_MANAGER'
           AND p.permission_code IN ('change:create', 'org:freeze')
    ) <> 2 THEN
        RAISE EXCEPTION '补丁自检失败：PLANT_MANAGER 未授予 change:create + org:freeze';
    END IF;

    -- AUDITOR 只读：不得拿到任何新写权限
    IF EXISTS (
        SELECT 1
          FROM orgauth_authz.role r
          JOIN orgauth_authz.role_permission rp
            ON rp.tenant_id = r.tenant_id AND rp.role_id = r.role_id
           AND rp.transaction_to = 'infinity'::timestamptz
           AND rp.valid_to = 'infinity'::timestamptz
          JOIN orgauth_authz.permission p
            ON p.tenant_id = rp.tenant_id AND p.permission_id = rp.permission_id AND p.is_active
         WHERE r.tenant_id = 'T-DEMO'
           AND r.role_code = 'AUDITOR'
           AND p.permission_code IN ('change:create', 'change:execute', 'resource:register',
                                     'org:freeze', 'org:dissolve')
    ) THEN
        RAISE EXCEPTION '补丁自检失败：AUDITOR 只读角色不应获得写权限';
    END IF;
END
$do$;

COMMIT;

-- ---------------------------------------------------------------------------
-- 5. 结果一览（演示前一眼核对：期望 5 行，GROUP_ADMIN 5 / PLANT_MANAGER 2）
-- ---------------------------------------------------------------------------
SET app.current_tenant = 'T-DEMO';

SELECT p.permission_code, rt.resource_code,
       count(rp.role_permission_id) FILTER (WHERE rp.transaction_to = 'infinity'::timestamptz) AS granted_roles
  FROM orgauth_authz.permission p
  JOIN orgauth_authz.resource_type rt
    ON rt.tenant_id = p.tenant_id AND rt.resource_type_id = p.resource_type_id
  LEFT JOIN orgauth_authz.role_permission rp
    ON rp.tenant_id = p.tenant_id AND rp.permission_id = p.permission_id
 WHERE p.tenant_id = 'T-DEMO'
   AND p.permission_code IN ('org:freeze', 'org:dissolve', 'change:create',
                             'change:execute', 'resource:register')
 GROUP BY p.permission_code, rt.resource_code
 ORDER BY p.permission_code;

RESET app.current_tenant;
