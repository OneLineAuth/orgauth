-- =============================================================================
-- 审批闸门b · 验收夹具：审批人 + approval:decide 权限（租户 T-ASOF-DEMO）
--
-- 前置：ai-stage0/fixture.sql → ai-stage1/agent-fixture.sql → ai-stage2/param-fixture.sql
-- 本文件新增：
--   · approval:decide 的资源类型与权限（V41 只给 T-SYSTEM 登记，演示租户要单独补）
--   · 审批人 P-MANAGER-01（任职 ASG_MANAGER1）+ 绑定已存在的 R-AGENT-ADMIN
--     （复用它的 scope_policy，避免再造一套范围）
--   · R-AGENT-ADMIN 增加 approval:decide 权限
--   · 把 mail.send 标成 HIGH（否则不会触发审批）
--
-- 审批人必须 ≠ 发起人：发起人是 P-AGENT1（Agent）/ P-ASOF2（委托人），
-- 这里用 P-MANAGER-01，满足职责分离。
-- =============================================================================

\set ON_ERROR_STOP on

SET search_path = orgauth_core, orgauth_assign, orgauth_authz, public;
SET app.current_tenant = 'T-ASOF-DEMO';

DELETE FROM orgauth_authz.role_permission WHERE tenant_id = 'T-ASOF-DEMO'
  AND role_permission_id = 'RP-AGENT-APPROVE';
DELETE FROM orgauth_authz.role_assignment WHERE tenant_id = 'T-ASOF-DEMO'
  AND role_assignment_id = 'RA-MANAGER-1';
DELETE FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id = 'T-ASOF-DEMO'
  AND assignment_id = 'ASG_MANAGER1';
DELETE FROM orgauth_assign.assignment WHERE tenant_id = 'T-ASOF-DEMO'
  AND assignment_id = 'ASG_MANAGER1';
DELETE FROM orgauth_core.party WHERE tenant_id = 'T-ASOF-DEMO'
  AND party_id = 'P-MANAGER-01';
DELETE FROM orgauth_authz.permission WHERE tenant_id = 'T-ASOF-DEMO'
  AND permission_id = 'P-APPROVAL-DECIDE-DEMO';
DELETE FROM orgauth_authz.resource_type WHERE tenant_id = 'T-ASOF-DEMO'
  AND resource_type_id = 'RT-APPROVAL-DEMO';

-- 1. 目录：approval:decide
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active,
     created_by, updated_by)
VALUES ('RT-APPROVAL-DEMO', 'T-ASOF-DEMO', 'approval', '审批', '["decide"]'::jsonb, TRUE,
        'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active,
     created_by, updated_by)
VALUES ('P-APPROVAL-DECIDE-DEMO', 'T-ASOF-DEMO', 'RT-APPROVAL-DEMO', 'approval:decide',
        '审批-决策', TRUE, 'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RP-AGENT-APPROVE', 'T-ASOF-DEMO', 'R-AGENT-ADMIN', 'P-APPROVAL-DECIDE-DEMO',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity');

-- 2. 审批人：当事人 + 任职（源表与快照都要）
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active, created_by, updated_by)
VALUES ('P-MANAGER-01', 'T-ASOF-DEMO', 'P-MANAGER-01', 'PERSON', '李经理', TRUE,
        'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, org_nature, is_primary,
     assignment_type, record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to)
VALUES ('ASG_MANAGER1', 'T-ASOF-DEMO', 'P-MANAGER-01', 'OU_ASOF_DEPT1', 'EMPLOYMENT', TRUE,
        'PRIMARY', 'ACTIVE', 1, '2025-01-01T00:00:00Z', 'infinity',
        '2025-01-01T00:00:00Z', 'infinity');

INSERT INTO orgauth_authz.authz_assignment_snapshot
    (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
     assignment_type, org_nature, record_status, valid_from, valid_to,
     transaction_from, transaction_to)
VALUES ('T-ASOF-DEMO', 'ASG_MANAGER1', 1, 'P-MANAGER-01', 'OU_ASOF_DEPT1', TRUE,
        'EMPLOYMENT', 'EMPLOYMENT', 'ACTIVE', '2025-01-01T00:00:00Z', 'infinity',
        '2025-01-01T00:00:00Z', 'infinity');

INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RA-MANAGER-1', 'T-ASOF-DEMO', 'R-AGENT-ADMIN', 'ASSIGNMENT', 'ASG_MANAGER1',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity');

-- 3. 把工具标成高风险（审批能力 的触发条件）
UPDATE orgauth_authz.tool_registry
   SET risk_level = 'HIGH'
 WHERE tenant_id = 'T-ASOF-DEMO' AND tool_id = 'TOOL-MAIL-SEND';

RESET app.current_tenant;

SELECT 'approval_decide_perm' AS item, count(*)::text AS n
  FROM orgauth_authz.permission
 WHERE tenant_id = 'T-ASOF-DEMO' AND permission_code = 'approval:decide'
UNION ALL
SELECT 'approver_role_perm', count(*)::text
  FROM orgauth_authz.role_permission
 WHERE tenant_id = 'T-ASOF-DEMO' AND role_permission_id = 'RP-AGENT-APPROVE'
UNION ALL
SELECT 'approver_snapshot', count(*)::text
  FROM orgauth_authz.authz_assignment_snapshot
 WHERE tenant_id = 'T-ASOF-DEMO' AND assignment_id = 'ASG_MANAGER1'
UNION ALL
SELECT 'tool_high', count(*)::text
  FROM orgauth_authz.tool_registry
 WHERE tenant_id = 'T-ASOF-DEMO' AND risk_level = 'HIGH';
