-- =============================================================================
-- Agent 与委托 · 验收 C（真库）的确定性夹具：Agent 主体 + 委托链
--
-- 前置：先跑过早期版本 的夹具（platform/scripts/ai-stage0/fixture.sql），
--       本文件复用同一租户 T-ASOF-DEMO 的视图/目录/角色骨架：
--         VIEW  = V-ASOF-ADMIN-000000000001（view_code=ASOF）
--         PERM  = asof_demo:read
--         组织树 = OU_ASOF_ROOT ├ OU_ASOF_DEPT_OLD ├ OU_ASOF_SUB1（拆分前）
--                              ├ OU_ASOF_DEPT1          （拆分后）
--                              └ OU_ASOF_DEPT2
--
-- 本文件新增（可反复执行，先删后建）：
--   P-AGENT1    Agent 主体（party_type=AGENT），任职 ASG_AGENT1 挂在 OU_ASOF_DEPT1
--   P-ASOF2     委托人（PERSON），任职 ASG_ASOF_2 挂在 OU_ASOF_DEPT1
--   R-AGENT-ADMIN  Agent 自带的管理员角色：范围 ALL（用来验红线"自带管理员也不放大"）
--   R-DEPT1        委托人的窄角色：范围 ORG_TREE(OU_ASOF_DEPT1)
--   DLG-VALID      P-AGENT1 代表 P-ASOF2，有效期覆盖当前（用例 1 / 3）
--   DLG-EXPIRED    P-AGENT1 代表 P-ASOF（早期版本 的委托人），有效期已过（用例 4）
--
-- 为什么委托人用"窄范围 + 兄弟部门"：
--   只有当 Agent 的范围（ALL）严格大于委托人（DEPT1）时，"并集"与"交集"
--   才会给出不同答案——否则红线用例没有判别力。
-- =============================================================================

\set ON_ERROR_STOP on

SET search_path = orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, public;
SET app.current_tenant = 'T-ASOF-DEMO';

-- ---------------------------------------------------------------------------
-- 0. 幂等清理
-- ---------------------------------------------------------------------------
DELETE FROM orgauth_authz.agent_delegation        WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role_assignment         WHERE tenant_id = 'T-ASOF-DEMO'
  AND role_assignment_id IN ('RA-AGENT-1','RA-ASOF2-1');
DELETE FROM orgauth_authz.role_scope_policy       WHERE tenant_id = 'T-ASOF-DEMO'
  AND role_scope_policy_id IN ('RSP-AGENT-ALL','RSP-ASOF2-DEPT1');
DELETE FROM orgauth_authz.role_permission         WHERE tenant_id = 'T-ASOF-DEMO'
  AND role_permission_id IN ('RP-AGENT-1','RP-ASOF2-1');
DELETE FROM orgauth_authz.scope_policy            WHERE tenant_id = 'T-ASOF-DEMO'
  AND policy_id IN ('SP-AGENT-ALL','SP-ASOF2-DEPT1');
DELETE FROM orgauth_authz.role                    WHERE tenant_id = 'T-ASOF-DEMO'
  AND role_id IN ('R-AGENT-ADMIN','R-DEPT1');
DELETE FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id = 'T-ASOF-DEMO'
  AND assignment_id IN ('ASG_AGENT1','ASG_ASOF_2');
DELETE FROM orgauth_assign.assignment             WHERE tenant_id = 'T-ASOF-DEMO'
  AND assignment_id IN ('ASG_AGENT1','ASG_ASOF_2');
DELETE FROM orgauth_authz.authz_org_isolation_snapshot WHERE tenant_id = 'T-ASOF-DEMO'
  AND org_unit_id IN ('OU_AGENT1','OU_ASOF2');
DELETE FROM orgauth_core.party                    WHERE tenant_id = 'T-ASOF-DEMO'
  AND party_id IN ('P-AGENT1','P-ASOF2');

-- ---------------------------------------------------------------------------
-- 1. 主体：Agent 与委托人
--    party_type：AGENT 只有在 V38 放开 CHECK 之后才允许 —— 这一步跑不通就说明迁移没到位
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active, created_by, updated_by)
VALUES ('P-AGENT1', 'T-ASOF-DEMO', 'P-AGENT1', 'AGENT',  '合同审查 Agent', TRUE, 'SYSTEM', 'SYSTEM'),
       ('P-ASOF2',  'T-ASOF-DEMO', 'P-ASOF2',  'PERSON', '张伟',          TRUE, 'SYSTEM', 'SYSTEM');

-- ---------------------------------------------------------------------------
-- 2. 任职：源表 + authz 快照 + 隔离读模型（三处都要，否则判定链读不到）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, org_nature, is_primary,
     assignment_type, record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to)
VALUES ('ASG_AGENT1', 'T-ASOF-DEMO', 'P-AGENT1', 'OU_ASOF_DEPT1', 'EMPLOYMENT', TRUE,
        'PRIMARY', 'ACTIVE', 1, '2025-01-01T00:00:00Z', 'infinity',
        '2025-01-01T00:00:00Z', 'infinity'),
       ('ASG_ASOF_2', 'T-ASOF-DEMO', 'P-ASOF2',  'OU_ASOF_DEPT1', 'EMPLOYMENT', TRUE,
        'PRIMARY', 'ACTIVE', 1, '2025-01-01T00:00:00Z', 'infinity',
        '2025-01-01T00:00:00Z', 'infinity');

INSERT INTO orgauth_authz.authz_assignment_snapshot
    (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
     assignment_type, org_nature, record_status, valid_from, valid_to,
     transaction_from, transaction_to)
VALUES ('T-ASOF-DEMO', 'ASG_AGENT1', 1, 'P-AGENT1', 'OU_ASOF_DEPT1', TRUE,
        'EMPLOYMENT', 'EMPLOYMENT', 'ACTIVE', '2025-01-01T00:00:00Z', 'infinity',
        '2025-01-01T00:00:00Z', 'infinity'),
       ('T-ASOF-DEMO', 'ASG_ASOF_2', 1, 'P-ASOF2', 'OU_ASOF_DEPT1', TRUE,
        'EMPLOYMENT', 'EMPLOYMENT', 'ACTIVE', '2025-01-01T00:00:00Z', 'infinity',
        '2025-01-01T00:00:00Z', 'infinity');

-- ---------------------------------------------------------------------------
-- 3. 两个角色：Agent 的 ALL（管理员）与委托人的窄范围（DEPT1 子树）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active, created_by, updated_by)
VALUES ('R-AGENT-ADMIN', 'T-ASOF-DEMO', 'AGENT_ADMIN', 'Agent 管理员（Agent 能力 红线用）', 'GLOBAL',
        TRUE, 'SYSTEM', 'SYSTEM'),
       ('R-DEPT1', 'T-ASOF-DEMO', 'DEPT1_READER', 'DEPT1 部门读者', 'ORG', TRUE, 'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value, view_id, is_active,
     created_by, updated_by)
VALUES ('SP-AGENT-ALL', 'T-ASOF-DEMO', 'Agent 管理员：全部', 'ALL', '{}'::jsonb,
        'V-ASOF-ADMIN-000000000001', TRUE, 'SYSTEM', 'SYSTEM'),
       ('SP-ASOF2-DEPT1', 'T-ASOF-DEMO', '委托人：仅 DEPT1 子树', 'ORG_TREE',
        '{"org_unit_id":"OU_ASOF_DEPT1"}'::jsonb, 'V-ASOF-ADMIN-000000000001', TRUE,
        'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RP-AGENT-1', 'T-ASOF-DEMO', 'R-AGENT-ADMIN', 'P-ASOF-READ',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
       ('RP-ASOF2-1', 'T-ASOF-DEMO', 'R-DEPT1', 'P-ASOF-READ',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity');

INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RSP-AGENT-ALL', 'T-ASOF-DEMO', 'R-AGENT-ADMIN', 'SP-AGENT-ALL', NULL,
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
       ('RSP-ASOF2-DEPT1', 'T-ASOF-DEMO', 'R-DEPT1', 'SP-ASOF2-DEPT1', NULL,
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity');

INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RA-AGENT-1', 'T-ASOF-DEMO', 'R-AGENT-ADMIN', 'ASSIGNMENT', 'ASG_AGENT1',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
       ('RA-ASOF2-1', 'T-ASOF-DEMO', 'R-DEPT1', 'ASSIGNMENT', 'ASG_ASOF_2',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity');

-- ---------------------------------------------------------------------------
-- 4. 委托：一条有效（代表张伟）、一条已过期（代表早期版本 的 P-ASOF）
--    有效期故意用固定历史区间：用例 4 不依赖"脚本什么时候跑"
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.agent_delegation
    (delegation_id, tenant_id, agent_id, on_behalf_of, acting_assignment_id,
     granted_by, reason, valid_from, valid_to, transaction_from, transaction_to, status)
VALUES ('DLG-VALID', 'T-ASOF-DEMO', 'P-AGENT1', 'P-ASOF2', 'ASG_ASOF_2',
        'P-ADMIN', '合同审查 Agent 代表张伟处理订单', '2025-01-01T00:00:00Z', 'infinity',
        '2025-01-01T00:00:00Z', 'infinity', 'ACTIVE'),
       ('DLG-EXPIRED', 'T-ASOF-DEMO', 'P-AGENT1', 'P-ASOF', 'ASG_ASOF_1',
        'P-ADMIN', '历史委托（已过期，用于验收时点语义）', '2025-11-10T00:00:00Z', '2026-06-01T00:00:00Z',
        '2025-11-10T00:00:00Z', 'infinity', 'ACTIVE');

RESET app.current_tenant;

-- 自检：三样东西必须同时存在，否则说明脚本没跑对
SELECT 'delegation_valid'   AS item, count(*)::text AS n FROM orgauth_authz.agent_delegation
 WHERE tenant_id = 'T-ASOF-DEMO' AND delegation_id = 'DLG-VALID'
UNION ALL
SELECT 'delegation_expired', count(*)::text FROM orgauth_authz.agent_delegation
 WHERE tenant_id = 'T-ASOF-DEMO' AND delegation_id = 'DLG-EXPIRED'
UNION ALL
SELECT 'agent_party',        count(*)::text FROM orgauth_core.party
 WHERE tenant_id = 'T-ASOF-DEMO' AND party_id = 'P-AGENT1' AND party_type = 'AGENT';
