-- =============================================================================
-- 仅用于测试 409 冲突路径：在 T-DEMO 下造一个专用组织 OU-P07-CONFLICT，
-- 并为它造一条 PENDING 变更。不与其他演示组织共用互斥锁。
-- 前置：demo-seed 已执行；本脚本可重复执行（先删同键再插）。
-- =============================================================================
DELETE FROM orgauth_org.org_change_event
 WHERE tenant_id = 'T-DEMO'
   AND change_id = 'CHG-P07-CONFLICT';

DELETE FROM orgauth_org.org_hierarchy
 WHERE tenant_id = 'T-DEMO'
   AND child_id = 'OU-P07-CONFLICT';

DELETE FROM orgauth_org.org_unit
 WHERE tenant_id = 'T-DEMO'
   AND org_unit_id = 'OU-P07-CONFLICT';

INSERT INTO orgauth_org.org_unit
    (org_unit_id, tenant_id, org_code, org_name, org_nature, legal_entity_id,
     lifecycle_status, ext, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('OU-P07-CONFLICT', 'T-DEMO', 'OC-P07-CONFLICT', '409 冲突测试专用组织',
     'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

INSERT INTO orgauth_org.org_hierarchy
    (hierarchy_id, tenant_id, view_id, parent_id, child_id, path, depth,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
VALUES
    ('H-OU-P07-CONFLICT', 'T-DEMO', 'V-ADMIN-DEMO', 'OU-GROUP', 'OU-P07-CONFLICT',
     'OU_GROUP.OU_P07_CONFLICT'::ltree, 2, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

INSERT INTO orgauth_org.org_change_event
    (change_id, tenant_id, change_type, target_scope, target_org_unit_id,
     status, effect_date, operator_id, created_by, updated_by)
VALUES
    ('CHG-P07-CONFLICT', 'T-DEMO', 'SPLIT', 'ORG', 'OU-P07-CONFLICT',
     'PENDING', CURRENT_DATE, 'P-DEMO-001', 'P-DEMO-001', 'P-DEMO-001');
