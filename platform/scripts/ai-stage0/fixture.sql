-- =============================================================================
-- AI 能力 · 验收 B（as_of 生效）的确定性夹具
--
-- 用法：由 asof-acceptance.sh / asof-acceptance.ps1 调用，不要手工执行。
--   必需变量：-v split_at=<ISO8601 UTC>   （"部门拆分"发生的那一瞬）
--   必需会话：SET app.current_tenant = 'T-ASOF-DEMO'（本文件内已设置，RLS FORCE 下必需）
--
-- 造的是"一次部门拆分"：
--
--   拆分前（valid_to = split_at）                拆分后（valid_from = split_at）
--   OU_ASOF_ROOT                                  OU_ASOF_ROOT
--    └ OU_ASOF_DEPT_OLD                           ├ OU_ASOF_DEPT1
--       └ OU_ASOF_SUB1                            └ OU_ASOF_DEPT2
--
-- 范围策略始终指向 OU_ASOF_ROOT，因此：
--   as_of = split_at - 1d  → 可见 {ROOT, DEPT_OLD, SUB1}（旧部门）
--   as_of = split_at + 1d  → 可见 {ROOT, DEPT1, DEPT2}（只有新部门）
--   不传 as_of             → 两轴取 now（now > split_at）→ 与"拆分后"一致
--
-- 为什么只写 authz 快照表、不写 orgauth_org.org_unit：
--   visible-orgs 的读路径在 TD-007 之后只读 orgauth_authz.authz_*_snapshot
--   （见 AuthzQueryMapper.xml），写 org_unit 反而会制造"源表与快照不一致"的假象。
-- =============================================================================

\set ON_ERROR_STOP on

SET search_path = orgauth_core, orgauth_org, orgauth_authz, public;
SET app.current_tenant = 'T-ASOF-DEMO';

-- ---------------------------------------------------------------------------
-- 0. 幂等清理（按外键/引用顺序，先子后父）
-- ---------------------------------------------------------------------------
DELETE FROM orgauth_authz.role_assignment       WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role_scope_policy     WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role_permission       WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.scope_policy          WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.permission            WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.resource_type         WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role                  WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.authz_org_path_snapshot   WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.authz_org_view_snapshot   WHERE tenant_id = 'T-ASOF-DEMO';
-- 隔离侧：org_isolation_membership.org_unit_id 指向 org_unit，必须先于 org_unit 删；
-- authz_org_isolation_snapshot 指向 org_unit 的隔离归属，同理。
DELETE FROM orgauth_authz.authz_org_isolation_snapshot  WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.isolation_unit_stat           WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.org_isolation_membership        WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_assign.assignment                   WHERE tenant_id = 'T-ASOF-DEMO';
-- 人员（assignment.party_id 有 FK 指向 orgauth_core.party）
DELETE FROM orgauth_core.party                          WHERE tenant_id = 'T-ASOF-DEMO';
-- 组织源表与编码登记簿（V9 的复用护栏会让"同一编码第二次出现"直接报错，必须一起清）
DELETE FROM orgauth_org.org_unit                        WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.org_code_registry               WHERE tenant_id = 'T-ASOF-DEMO';
-- 隔离单元：isolation_unit 有 FK 指向 tenant，最后删（否则 fk_iu_tenant 挡住 tenant 删除）
DELETE FROM orgauth_org.isolation_unit                  WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.org_view_definition             WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_core.tenant                         WHERE tenant_id = 'T-ASOF-DEMO';

-- ---------------------------------------------------------------------------
-- 1. 租户 + 视图（scope_policy.view_id 有 FK 指向 org_view_definition，两处都要写）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.tenant
    (tenant_id, tenant_name, policy_version, license_status, is_active, created_by, updated_by)
VALUES ('T-ASOF-DEMO', '早期版本 as_of 验收租户', 1, 'ACTIVE', TRUE, 'SYSTEM', 'SYSTEM');

-- ROOT 隔离单元：V26 的 tg_org_unit_default_isolation 会拒绝"没有 ROOT 单元的租户"插入组织节点
-- （fail-closed）。先建它，后续 org_unit 的隔离归属由同一个触发器自动写入——
-- 于是 /check 的隔离闸门在本租户上也能正常解析，验收脚本不会因为"没造隔离数据"而 DENY。
INSERT INTO orgauth_org.isolation_unit
    (isolation_unit_id, tenant_id, unit_code, unit_name, parent_unit_id, path, depth, is_root, is_active)
VALUES ('IU-ROOT-T-ASOF-DEMO', 'T-ASOF-DEMO', 'ROOT', '隔离根单元', NULL, 'ROOT'::ltree, 1, TRUE, TRUE)
ON CONFLICT DO NOTHING;

INSERT INTO orgauth_org.org_view_definition
    (view_id, tenant_id, view_code, view_name, allowed_org_natures, membership_carrier,
     participates_in_legal_reporting, is_active, created_by, updated_by)
VALUES ('V-ASOF-ADMIN-000000000001', 'T-ASOF-DEMO', 'ASOF', '早期版本 as_of 验收视图',
        '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', FALSE, TRUE, 'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active, created_by, updated_by)
VALUES ('P-ASOF', 'T-ASOF-DEMO', 'P-ASOF', 'PERSON', '早期版本 验收人员', TRUE, 'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.authz_org_view_snapshot
    (tenant_id, view_id, view_code, view_name, is_active)
VALUES ('T-ASOF-DEMO', 'V-ASOF-ADMIN-000000000001', 'ASOF', '早期版本 as_of 验收视图', TRUE);

-- ---------------------------------------------------------------------------
-- 2. 组织源表（org_unit）：authz 侧读的是快照，但 checks/orphan_check.sql 会校验
--    assignment.org_unit_id → orgauth_org.org_unit，缺了会留下 1 条逻辑孤儿。
--    lifecycle：旧部门在 split_at 撤销，新部门在 split_at 成立——与快照的 valid 轴一致。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_unit
    (org_unit_id, tenant_id, org_code, org_name, org_nature, lifecycle_status,
     record_status, version_no, valid_from, valid_to, transaction_from, transaction_to,
     created_by, updated_by)
VALUES
    ('OU_ASOF_ROOT', 'T-ASOF-DEMO', 'OU_ASOF_ROOT', '验收根节点', 'EMPLOYMENT', 'NORMAL',
     'ACTIVE', 1, :'split_at'::timestamptz - interval '365 days', 'infinity',
     :'split_at'::timestamptz - interval '365 days', 'infinity', 'SYSTEM', 'SYSTEM'),
    ('OU_ASOF_DEPT_OLD', 'T-ASOF-DEMO', 'OU_ASOF_DEPT_OLD', '拆分前旧部门', 'EMPLOYMENT', 'DISSOLVED',
     'ACTIVE', 1, :'split_at'::timestamptz - interval '365 days', :'split_at'::timestamptz,
     :'split_at'::timestamptz - interval '365 days', 'infinity', 'SYSTEM', 'SYSTEM'),
    ('OU_ASOF_SUB1', 'T-ASOF-DEMO', 'OU_ASOF_SUB1', '旧部门下属', 'EMPLOYMENT', 'DISSOLVED',
     'ACTIVE', 1, :'split_at'::timestamptz - interval '365 days', :'split_at'::timestamptz,
     :'split_at'::timestamptz - interval '365 days', 'infinity', 'SYSTEM', 'SYSTEM'),
    ('OU_ASOF_DEPT1', 'T-ASOF-DEMO', 'OU_ASOF_DEPT1', '拆分后新部门1', 'EMPLOYMENT', 'NORMAL',
     'ACTIVE', 1, :'split_at'::timestamptz, 'infinity',
     :'split_at'::timestamptz - interval '365 days', 'infinity', 'SYSTEM', 'SYSTEM'),
    ('OU_ASOF_DEPT2', 'T-ASOF-DEMO', 'OU_ASOF_DEPT2', '拆分后新部门2', 'EMPLOYMENT', 'NORMAL',
     'ACTIVE', 1, :'split_at'::timestamptz, 'infinity',
     :'split_at'::timestamptz - interval '365 days', 'infinity', 'SYSTEM', 'SYSTEM');

-- ---------------------------------------------------------------------------
-- 3. 隔离归属的 authz 读模型
--    V26 的触发器只写 org_isolation_membership（源侧）；/check 读的是本 schema 的
--    authz_org_isolation_snapshot（由快照消费者写入）。夹具没有消费者，所以直接写读模型，
--    否则 /check 一律 ISOLATION_UNRESOLVED（这正是 fail-closed 的正确表现，但演示不该卡在这）。
--    isolation_unit_stat 由 V29/V30 的触发器自动维护，不手工写。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_org_isolation_snapshot
    (tenant_id, org_unit_id, version_no, isolation_unit_id, isolation_path, record_status,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES
    ('T-ASOF-DEMO', 'OU_ASOF_ROOT',     1, 'IU-ROOT-T-ASOF-DEMO', 'ROOT', 'ACTIVE',
     '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
    ('T-ASOF-DEMO', 'OU_ASOF_DEPT_OLD', 1, 'IU-ROOT-T-ASOF-DEMO', 'ROOT', 'ACTIVE',
     '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
    ('T-ASOF-DEMO', 'OU_ASOF_SUB1',     1, 'IU-ROOT-T-ASOF-DEMO', 'ROOT', 'ACTIVE',
     '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
    ('T-ASOF-DEMO', 'OU_ASOF_DEPT1',    1, 'IU-ROOT-T-ASOF-DEMO', 'ROOT', 'ACTIVE',
     '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
    ('T-ASOF-DEMO', 'OU_ASOF_DEPT2',    1, 'IU-ROOT-T-ASOF-DEMO', 'ROOT', 'ACTIVE',
     '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 4. 组织层级快照：两套时期，valid 轴在 split_at 处切开
--    注意 ltree 的 label 只允许 [A-Za-z0-9_]，所以 org id 里不能出现 '-'
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_org_path_snapshot
    (tenant_id, hierarchy_id, version_no, view_id, parent_id, child_id, path, depth,
     record_status, valid_from, valid_to, transaction_from, transaction_to)
VALUES
    -- 拆分前
    ('T-ASOF-DEMO', 'H-ASOF-1', 1, 'V-ASOF-ADMIN-000000000001', NULL,
     'OU_ASOF_ROOT', 'OU_ASOF_ROOT', 1, 'ACTIVE',
     :'split_at'::timestamptz - interval '365 days', :'split_at'::timestamptz,
     :'split_at'::timestamptz - interval '365 days', 'infinity'),
    ('T-ASOF-DEMO', 'H-ASOF-2', 1, 'V-ASOF-ADMIN-000000000001', 'OU_ASOF_ROOT',
     'OU_ASOF_DEPT_OLD', 'OU_ASOF_ROOT.OU_ASOF_DEPT_OLD', 2, 'ACTIVE',
     :'split_at'::timestamptz - interval '365 days', :'split_at'::timestamptz,
     :'split_at'::timestamptz - interval '365 days', 'infinity'),
    ('T-ASOF-DEMO', 'H-ASOF-3', 1, 'V-ASOF-ADMIN-000000000001', 'OU_ASOF_DEPT_OLD',
     'OU_ASOF_SUB1', 'OU_ASOF_ROOT.OU_ASOF_DEPT_OLD.OU_ASOF_SUB1', 3, 'ACTIVE',
     :'split_at'::timestamptz - interval '365 days', :'split_at'::timestamptz,
     :'split_at'::timestamptz - interval '365 days', 'infinity'),
    -- 拆分后
    ('T-ASOF-DEMO', 'H-ASOF-4', 1, 'V-ASOF-ADMIN-000000000001', NULL,
     'OU_ASOF_ROOT', 'OU_ASOF_ROOT', 1, 'ACTIVE',
     :'split_at'::timestamptz, 'infinity',
     :'split_at'::timestamptz - interval '365 days', 'infinity'),
    ('T-ASOF-DEMO', 'H-ASOF-5', 1, 'V-ASOF-ADMIN-000000000001', 'OU_ASOF_ROOT',
     'OU_ASOF_DEPT1', 'OU_ASOF_ROOT.OU_ASOF_DEPT1', 2, 'ACTIVE',
     :'split_at'::timestamptz, 'infinity',
     :'split_at'::timestamptz - interval '365 days', 'infinity'),
    ('T-ASOF-DEMO', 'H-ASOF-6', 1, 'V-ASOF-ADMIN-000000000001', 'OU_ASOF_ROOT',
     'OU_ASOF_DEPT2', 'OU_ASOF_ROOT.OU_ASOF_DEPT2', 2, 'ACTIVE',
     :'split_at'::timestamptz, 'infinity',
     :'split_at'::timestamptz - interval '365 days', 'infinity');

-- ---------------------------------------------------------------------------
-- 3. 任职快照（valid 区间覆盖两个时期，变化的只是组织树）
--    同时写一条源表 orgauth_assign.assignment：checks/orphan_check.sql 会校验
--    role_assignment.carrier_id[ASSIGNMENT] → orgauth_assign.assignment，
--    只写 authz 快照会留下 1 条"逻辑孤儿"，把 CI 每日的孤儿检查打成非 0。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, org_nature, is_primary,
     assignment_type, record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to)
VALUES ('ASG_ASOF_1', 'T-ASOF-DEMO', 'P-ASOF', 'OU_ASOF_DEPT_OLD', 'EMPLOYMENT', TRUE,
        'PRIMARY', 'ACTIVE', 1,
        :'split_at'::timestamptz - interval '365 days', 'infinity',
        :'split_at'::timestamptz - interval '365 days', 'infinity');

INSERT INTO orgauth_authz.authz_assignment_snapshot
    (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
     assignment_type, org_nature, record_status, valid_from, valid_to,
     transaction_from, transaction_to)
VALUES ('T-ASOF-DEMO', 'ASG_ASOF_1', 1, 'P-ASOF', 'OU_ASOF_DEPT_OLD', TRUE,
        'EMPLOYMENT', 'EMPLOYMENT', 'ACTIVE',
        :'split_at'::timestamptz - interval '365 days', 'infinity',
        :'split_at'::timestamptz - interval '365 days', 'infinity');

-- ---------------------------------------------------------------------------
-- 4. 目录：资源类型 / 权限（permission_code 必须含冒号）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active,
     created_by, updated_by)
VALUES ('RT-ASOF-DEMO', 'T-ASOF-DEMO', 'asof_demo', '早期版本 验收资源',
        '["read"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active,
     created_by, updated_by)
VALUES ('P-ASOF-READ', 'T-ASOF-DEMO', 'RT-ASOF-DEMO', 'asof_demo:read', '早期版本 验收读取',
        TRUE, 'SYSTEM', 'SYSTEM');

-- ---------------------------------------------------------------------------
-- 5. 角色 + 授权链（角色 → 权限；角色 → 范围策略 → ORG_TREE(ROOT)）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active, created_by, updated_by)
VALUES ('R-ASOF', 'T-ASOF-DEMO', 'ASOF_READER', '早期版本 验收角色', 'ORG', TRUE, 'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value, view_id, is_active,
     created_by, updated_by)
VALUES ('SP-ASOF-ROOT', 'T-ASOF-DEMO', '早期版本 验收：根子树', 'ORG_TREE',
        '{"org_unit_id":"OU_ASOF_ROOT"}'::jsonb, 'V-ASOF-ADMIN-000000000001', TRUE,
        'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RP-ASOF-1', 'T-ASOF-DEMO', 'R-ASOF', 'P-ASOF-READ',
        :'split_at'::timestamptz - interval '365 days', 'infinity',
        :'split_at'::timestamptz - interval '365 days', 'infinity');

INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RSP-ASOF-1', 'T-ASOF-DEMO', 'R-ASOF', 'SP-ASOF-ROOT', NULL,
        :'split_at'::timestamptz - interval '365 days', 'infinity',
        :'split_at'::timestamptz - interval '365 days', 'infinity');

INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RA-ASOF-1', 'T-ASOF-DEMO', 'R-ASOF', 'ASSIGNMENT', 'ASG_ASOF_1',
        :'split_at'::timestamptz - interval '365 days', 'infinity',
        :'split_at'::timestamptz - interval '365 days', 'infinity');

RESET app.current_tenant;
