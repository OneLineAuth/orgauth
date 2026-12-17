-- =============================================================================
-- 场景环境：T-ACME（虚构集团），用于真实业务链路验收
--
-- 和 T-DEMO 完全隔离：
--   - 12 个组织节点（集团/研发/平台/核心/数据/产品/销售/华东/华北/HR/财务/法务）
--   - 8 个人、9 条任职（含 1 条跨部门兼任）
--   - 管理者角色 + ORG_TREE 范围策略（研发中心子树）
--   - TD-007 快照同步种子（/check 读快照，不读 assign/org 表）
--
-- 本脚本会先删除 T-ACME 的全部数据再重建，只用于场景环境重置。
-- 不要放进 V1..V16 迁移链；演示/生产都不要执行。
-- 用法：
--   psql -h 127.0.0.1 -U postgres -d orgauth -f demo-scenario-acme.sql
-- =============================================================================

SET search_path = orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, public;

BEGIN;

-- ---------------------------------------------------------------------------
-- 1. 清理 T-ACME（只清这一个租户）
-- ---------------------------------------------------------------------------
DELETE FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.authz_org_path_snapshot  WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.authz_org_view_snapshot  WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.authz_snapshot_watermark WHERE tenant_id = 'T-ACME';

DELETE FROM orgauth_core.outbox_message WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_core.audit_log      WHERE tenant_id = 'T-ACME';

DELETE FROM orgauth_org.org_change_execution_log WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_org.org_change_impact_item   WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_org.org_change_mapping       WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_org.org_change_lock          WHERE tenant_id = 'T-ACME';
-- 先删回滚单（parent_change_id 非空），再删原单；不能把 ROLLBACK 的 parent 置空，
-- 否则会违反 ck_oce_rollback_parent。
DELETE FROM orgauth_org.org_change_event
 WHERE tenant_id = 'T-ACME' AND parent_change_id IS NOT NULL;
DELETE FROM orgauth_org.org_change_event
 WHERE tenant_id = 'T-ACME';

DELETE FROM orgauth_authz.role_assignment   WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.role_scope_policy WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.role_permission   WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.scope_policy      WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.role              WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.permission        WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_authz.resource_type     WHERE tenant_id = 'T-ACME';

DELETE FROM orgauth_assign.reporting_relationship WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_assign.assignment             WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_assign.org_membership         WHERE tenant_id = 'T-ACME';

DELETE FROM orgauth_org.org_hierarchy         WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_org.org_unit              WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_org.position              WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_org.org_view_definition   WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_core.party                WHERE tenant_id = 'T-ACME';
DELETE FROM orgauth_core.tenant               WHERE tenant_id = 'T-ACME';

-- ---------------------------------------------------------------------------
-- 2. 租户与视图
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.tenant (tenant_id, tenant_name, policy_version, license_status, is_active)
VALUES ('T-ACME', 'ACME 集团（场景）', 1, 'ACTIVE', TRUE);

INSERT INTO orgauth_org.org_view_definition
    (view_id, tenant_id, view_code, view_name, allowed_org_natures, membership_carrier)
VALUES ('V-ACME-ADMIN', 'T-ACME', 'ADMIN', '行政视图', '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT');

-- ---------------------------------------------------------------------------
-- 3. 12 个组织节点
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_unit
    (org_unit_id, tenant_id, org_code, org_name, org_nature, legal_entity_id,
     lifecycle_status, ext, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ACME_HQ',       'T-ACME', 'ACME-HQ',       'ACME 集团',     'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_RND',      'T-ACME', 'ACME-RND',      '研发中心',       'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_PLATFORM', 'T-ACME', 'ACME-PLATFORM', '平台工程部',     'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_CORE',     'T-ACME', 'ACME-CORE',     '核心平台组',     'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_DATA',     'T-ACME', 'ACME-DATA',     '数据平台组',     'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_PRODUCT',  'T-ACME', 'ACME-PRODUCT',  '产品部',         'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_SALES',    'T-ACME', 'ACME-SALES',    '销售中心',       'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_EAST',     'T-ACME', 'ACME-EAST',     '华东大区',       'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_WEST',     'T-ACME', 'ACME-WEST',     '华北大区',       'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_HR',       'T-ACME', 'ACME-HR',       '人力资源部',     'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_FIN',      'T-ACME', 'ACME-FIN',      '财务部',         'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACME_LEGAL',    'T-ACME', 'ACME-LEGAL',    '法务部',         'EMPLOYMENT', NULL, 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

-- ---------------------------------------------------------------------------
-- 4. 层级（ltree label = org_unit_id）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_hierarchy
    (hierarchy_id, tenant_id, view_id, parent_id, child_id, path, depth,
     record_status, version_no, valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('H-ACME-01', 'T-ACME', 'V-ACME-ADMIN', NULL,            'ACME_HQ',       'ACME_HQ',                         1, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-02', 'T-ACME', 'V-ACME-ADMIN', 'ACME_HQ',       'ACME_RND',      'ACME_HQ.ACME_RND',                2, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-03', 'T-ACME', 'V-ACME-ADMIN', 'ACME_RND',      'ACME_PLATFORM', 'ACME_HQ.ACME_RND.ACME_PLATFORM',  3, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-04', 'T-ACME', 'V-ACME-ADMIN', 'ACME_PLATFORM', 'ACME_CORE',     'ACME_HQ.ACME_RND.ACME_PLATFORM.ACME_CORE', 4, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-05', 'T-ACME', 'V-ACME-ADMIN', 'ACME_PLATFORM', 'ACME_DATA',     'ACME_HQ.ACME_RND.ACME_PLATFORM.ACME_DATA', 4, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-06', 'T-ACME', 'V-ACME-ADMIN', 'ACME_RND',      'ACME_PRODUCT',  'ACME_HQ.ACME_RND.ACME_PRODUCT',   3, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-07', 'T-ACME', 'V-ACME-ADMIN', 'ACME_HQ',       'ACME_SALES',    'ACME_HQ.ACME_SALES',              2, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-08', 'T-ACME', 'V-ACME-ADMIN', 'ACME_SALES',    'ACME_EAST',     'ACME_HQ.ACME_SALES.ACME_EAST',    3, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-09', 'T-ACME', 'V-ACME-ADMIN', 'ACME_SALES',    'ACME_WEST',     'ACME_HQ.ACME_SALES.ACME_WEST',    3, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-10', 'T-ACME', 'V-ACME-ADMIN', 'ACME_HQ',       'ACME_HR',       'ACME_HQ.ACME_HR',                 2, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-11', 'T-ACME', 'V-ACME-ADMIN', 'ACME_HQ',       'ACME_FIN',      'ACME_HQ.ACME_FIN',                2, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('H-ACME-12', 'T-ACME', 'V-ACME-ADMIN', 'ACME_HQ',       'ACME_LEGAL',    'ACME_HQ.ACME_LEGAL',              2, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

-- ---------------------------------------------------------------------------
-- 5. 人员与任职
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('P-ACME-CEO',  'T-ACME', 'PC-ACME-CEO',  'PERSON', '林致远', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ACME-RND',  'T-ACME', 'PC-ACME-RND',  'PERSON', '周明',   TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ACME-MGR',  'T-ACME', 'PC-ACME-MGR',  'PERSON', '陈曦',   TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ACME-ENG1', 'T-ACME', 'PC-ACME-ENG1', 'PERSON', '李想',   TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ACME-ENG2', 'T-ACME', 'PC-ACME-ENG2', 'PERSON', '王珂',   TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ACME-PM',   'T-ACME', 'PC-ACME-PM',   'PERSON', '赵敏',   TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ACME-SALES','T-ACME', 'PC-ACME-SALES','PERSON', '孙浩',   TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ACME-HR',   'T-ACME', 'PC-ACME-HR',   'PERSON', '吴静',   TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, position_id, org_nature, legal_entity_id,
     is_primary, assignment_type, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ASG-ACME-CEO',  'T-ACME', 'P-ACME-CEO',  'ACME_HQ',       NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-RND',  'T-ACME', 'P-ACME-RND',  'ACME_RND',      NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-MGR',  'T-ACME', 'P-ACME-MGR',  'ACME_PLATFORM', NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-ENG1', 'T-ACME', 'P-ACME-ENG1', 'ACME_CORE',     NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-ENG2', 'T-ACME', 'P-ACME-ENG2', 'ACME_CORE',     NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-PM',   'T-ACME', 'P-ACME-PM',   'ACME_PRODUCT',  NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-SALES','T-ACME', 'P-ACME-SALES','ACME_SALES',    NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-HR',   'T-ACME', 'P-ACME-HR',   'ACME_HR',       NULL, 'EMPLOYMENT', NULL, TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ACME-ENG1B','T-ACME', 'P-ACME-ENG1', 'ACME_DATA',     NULL, 'EMPLOYMENT', NULL, FALSE, 'CONCURRENT', 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

-- ---------------------------------------------------------------------------
-- 6. 管理者角色 + 研发子树范围
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('RT-ACME-ORDER', 'T-ACME', 'order', '订单', '["create","read","update","delete"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('PM-ACME-ORDER-DELETE', 'T-ACME', 'RT-ACME-ORDER', 'order:delete', '订单-删除', TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('RT-ACME-ORG', 'T-ACME', 'org', '组织', '["read","create","update"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('PM-ACME-ORG-READ', 'T-ACME', 'RT-ACME-ORG', 'org:read', '组织-查看', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ACME-ORG-CREATE', 'T-ACME', 'RT-ACME-ORG', 'org:create', '组织-新建', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ACME-ORG-UPDATE', 'T-ACME', 'RT-ACME-ORG', 'org:update', '组织-修改', TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('RT-ACME-AUDIT', 'T-ACME', 'audit', '审计日志', '["read"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('PM-ACME-AUDIT-READ', 'T-ACME', 'RT-ACME-AUDIT', 'audit:read', '审计日志-查看', TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('RT-ACME-CHANGE', 'T-ACME', 'change', '组织变更', '["create","read","execute"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('PM-ACME-CHANGE-CREATE', 'T-ACME', 'RT-ACME-CHANGE', 'change:create', '组织变更-新建', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ACME-CHANGE-EXECUTE', 'T-ACME', 'RT-ACME-CHANGE', 'change:execute', '组织变更-执行', TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('RT-ACME-ROLE', 'T-ACME', 'role', '角色', '["read","update"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('PM-ACME-ROLE-UPDATE', 'T-ACME', 'RT-ACME-ROLE', 'role:update', '角色-修改', TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active, created_by, created_at, updated_by, updated_at)
VALUES ('ROLE-ACME-MGR', 'T-ACME', 'RND_MANAGER', '研发经理', 'ORG', TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RP-ACME-MGR', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-ORDER-DELETE', 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-ACME-MGR-ORG', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-ORG-READ', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-ACME-MGR-ORG-CREATE', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-ORG-CREATE', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-ACME-MGR-ORG-UPDATE', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-ORG-UPDATE', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RP-ACME-MGR-AUDIT', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-AUDIT-READ', 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-ACME-MGR-CHANGE-CREATE', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-CHANGE-CREATE', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-ACME-MGR-CHANGE-EXECUTE', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-CHANGE-EXECUTE', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-ACME-MGR-ROLE-UPDATE', 'T-ACME', 'ROLE-ACME-MGR', 'PM-ACME-ROLE-UPDATE', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value, view_id, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('SP-ACME-RND', 'T-ACME', 'R&D subtree', 'ORG_TREE',
        jsonb_build_object('org_unit_id', 'ACME_RND'), 'V-ACME-ADMIN', TRUE,
        'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RSP-ACME-MGR', 'T-ACME', 'ROLE-ACME-MGR', 'SP-ACME-RND', NULL, 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES ('RA-ACME-MGR', 'T-ACME', 'ROLE-ACME-MGR', 'ASSIGNMENT', 'ASG-ACME-MGR', 'ACTIVE', 1,
        '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now());

-- ---------------------------------------------------------------------------
-- 7. TD-007 快照（/check、/auth/me 只读这些）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_assignment_snapshot
    (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
     assignment_type, org_nature, record_status,
     valid_from, valid_to, transaction_from, transaction_to, source_message_id, synced_at)
SELECT tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
       assignment_type, org_nature, record_status,
       valid_from, valid_to, transaction_from, transaction_to, NULL, now()
FROM orgauth_assign.assignment WHERE tenant_id = 'T-ACME';

INSERT INTO orgauth_authz.authz_org_path_snapshot
    (tenant_id, hierarchy_id, version_no, view_id, parent_id, child_id,
     path, depth, record_status, valid_from, valid_to, transaction_from, transaction_to,
     source_message_id, synced_at)
SELECT tenant_id, hierarchy_id, version_no, view_id, parent_id, child_id,
       path, depth, record_status, valid_from, valid_to, transaction_from, transaction_to, NULL, now()
FROM orgauth_org.org_hierarchy WHERE tenant_id = 'T-ACME';

INSERT INTO orgauth_authz.authz_org_view_snapshot
    (tenant_id, view_id, view_code, view_name, is_active, source_message_id, synced_at)
SELECT tenant_id, view_id, view_code, view_name, is_active, NULL, now()
FROM orgauth_org.org_view_definition WHERE tenant_id = 'T-ACME';

COMMIT;

SELECT 'T-ACME scenario ready' AS result,
       (SELECT count(*) FROM orgauth_org.org_unit WHERE tenant_id = 'T-ACME') AS org_units,
       (SELECT count(*) FROM orgauth_assign.assignment WHERE tenant_id = 'T-ACME') AS assignments,
       (SELECT count(*) FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id = 'T-ACME') AS snapshots;
