-- =============================================================================
-- OrgAuth· V8 · 种子数据
-- 依据：冻结包 §3.2 / §4 枚举 + 契约 §5 默认视图“ADMIN/FUNCTIONAL/VIRTUAL、
--       系统预置 resource_type（order / user_profile / report_finance）及其 permission、示例 role”
-- 前置：V7 已启用 FORCE RLS → 本脚本在会话内设置 app.current_tenant 以通过 WITH CHECK，
--       结束时 RESET（Flyway 单连接复用，必须复位，避免污染后续脚本）
-- 幂等：全部 INSERT ... ON CONFLICT DO NOTHING（依赖 V2/V5 的 U04/U05/U06/U07 唯一约束）
-- 说明：默认视图/demo 数据挂在系统内置租户 T-SYSTEM 下，正式环境由租户开通流程复制生成
-- =============================================================================

SET search_path = orgauth_core, orgauth_org, orgauth_authz, public;
SET app.current_tenant = 'T-SYSTEM';

-- -----------------------------------------------------------------------------
-- 1. 系统内置租户
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_core.tenant (tenant_id, tenant_name, policy_version, license_status, is_active, created_by, updated_by)
VALUES ('T-SYSTEM', 'OrgAuth系统内置租户', 1, 'ACTIVE', TRUE, 'SYSTEM', 'SYSTEM')
ON CONFLICT (tenant_id) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 2. 默认架构视图：ADMIN（行政）/ FUNCTIONAL（管理）/ VIRTUAL（虚拟）
--    allowed_org_natures 是视图合法性校验（C08）的唯一依据
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_org.org_view_definition
    (view_id, tenant_id, view_code, view_name, allowed_org_natures, membership_carrier, participates_in_legal_reporting, is_active, created_by, updated_by)
VALUES
    ('V-ADMIN-000000000000000000000001', 'T-SYSTEM', 'ADMIN', '行政架构',
     '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', TRUE, TRUE, 'SYSTEM', 'SYSTEM'),
    ('V-FUNCTIONAL-000000000000000001', 'T-SYSTEM', 'FUNCTIONAL', '管理架构',
     '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', FALSE, TRUE, 'SYSTEM', 'SYSTEM'),
    ('V-VIRTUAL-0000000000000000000001', 'T-SYSTEM', 'VIRTUAL', '虚拟架构',
     '["VIRTUAL","HYBRID"]'::jsonb, 'ORG_MEMBERSHIP', FALSE, TRUE, 'SYSTEM', 'SYSTEM')
ON CONFLICT (tenant_id, view_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 3. 系统预置资源类型
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, updated_by)
VALUES
    ('RT-ORDER-0000000000000000000001', 'T-SYSTEM', 'order', '订单',
     '["create","read","update","delete"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM'),
    ('RT-USERPROFILE-0000000000000001', 'T-SYSTEM', 'user_profile', '用户档案',
     '["read","update"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM'),
    ('RT-REPORTFINANCE-00000000000001', 'T-SYSTEM', 'report_finance', '财务报表',
     '["read","export"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM')
ON CONFLICT (tenant_id, resource_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 4. 系统预置功能权限项（resource:action）
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, updated_by)
VALUES
    ('P-ORDER-CREATE-0001',      'T-SYSTEM', 'RT-ORDER-0000000000000000000001', 'order:create',      '订单-新建', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-ORDER-READ-0001',        'T-SYSTEM', 'RT-ORDER-0000000000000000000001', 'order:read',        '订单-查询', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-ORDER-UPDATE-0001',      'T-SYSTEM', 'RT-ORDER-0000000000000000000001', 'order:update',      '订单-修改', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-ORDER-DELETE-0001',      'T-SYSTEM', 'RT-ORDER-0000000000000000000001', 'order:delete',      '订单-删除', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-USERPROFILE-READ-0001',  'T-SYSTEM', 'RT-USERPROFILE-0000000000000001', 'user_profile:read', '用户档案-查询', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-USERPROFILE-UPDATE-0001','T-SYSTEM', 'RT-USERPROFILE-0000000000000001', 'user_profile:update','用户档案-修改', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-REPORTFINANCE-READ-0001','T-SYSTEM', 'RT-REPORTFINANCE-00000000000001', 'report_finance:read',   '财务报表-查询', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-REPORTFINANCE-EXPORT-0001','T-SYSTEM','RT-REPORTFINANCE-00000000000001', 'report_finance:export', '财务报表-导出', TRUE, 'SYSTEM', 'SYSTEM')
ON CONFLICT (tenant_id, permission_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 5. 示例角色（覆盖三种 scope_type：GLOBAL / ORG / VIRTUAL_ORG）
--    角色与权限的关系（role_permission）属业务配置，不在此预置
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active, created_by, updated_by)
VALUES
    ('R-ADMIN-0001',  'T-SYSTEM', 'SYS_ADMIN',       '系统管理员',     'GLOBAL',      TRUE, 'SYSTEM', 'SYSTEM'),
    ('R-HRBP-0001',   'T-SYSTEM', 'HR_BP',           'HR 业务伙伴',    'ORG',         TRUE, 'SYSTEM', 'SYSTEM'),
    ('R-VCHAIR-0001', 'T-SYSTEM', 'VIRTUAL_CHAIR',   '虚拟组织主席',   'VIRTUAL_ORG', TRUE, 'SYSTEM', 'SYSTEM')
ON CONFLICT (tenant_id, role_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 6. 复位会话变量（FORCE RLS 下不复位会影响后续脚本）
-- -----------------------------------------------------------------------------
RESET app.current_tenant;
