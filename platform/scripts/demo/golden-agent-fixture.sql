-- =============================================================================
-- 真库 HTTP 用例 H7 专用：单一任职 + 委托 + tool:call
-- 幂等：先删后插；只动本文件自己的 ID
-- 前置：demo-seed + ai-demo-seed 已执行
-- =============================================================================
DELETE FROM orgauth_authz.agent_delegation WHERE tenant_id='T-DEMO' AND delegation_id='DLG-GOLDEN';
DELETE FROM orgauth_authz.role_assignment WHERE tenant_id='T-DEMO' AND role_assignment_id IN ('RA-GOLDEN-DELEG','RA-GOLDEN-AGENT');
DELETE FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id='T-DEMO' AND assignment_id IN ('ASG-GOLDEN-DELEG','ASG-GOLDEN-AGENT');
DELETE FROM orgauth_assign.assignment WHERE tenant_id='T-DEMO' AND assignment_id IN ('ASG-GOLDEN-DELEG','ASG-GOLDEN-AGENT');
DELETE FROM orgauth_core.party WHERE tenant_id='T-DEMO' AND party_id IN ('P-GOLDEN-DELEG','P-GOLDEN-AGENT');
DELETE FROM orgauth_authz.quota_policy WHERE tenant_id='T-DEMO' AND quota_policy_id='QP-GOLDEN-AGENT-DAY';

INSERT INTO orgauth_core.party (party_id, tenant_id, party_code, party_type, name, is_active, created_by, updated_by)
VALUES ('P-GOLDEN-DELEG','T-DEMO','PC-GOLDEN-DELEG','PERSON','演示委托人（黄金用例）',TRUE,'SEED','SEED'),
       ('P-GOLDEN-AGENT','T-DEMO','PC-GOLDEN-AGENT','AGENT','演示Agent（黄金用例）',TRUE,'SEED','SEED');

INSERT INTO orgauth_assign.assignment
  (assignment_id, tenant_id, party_id, org_unit_id, position_id, org_nature, legal_entity_id,
   is_primary, assignment_type, record_status, version_no,
   valid_from, valid_to, transaction_from, transaction_to, created_by, updated_by)
VALUES
  ('ASG-GOLDEN-DELEG','T-DEMO','P-GOLDEN-DELEG','OU-PLANTA',NULL,'EMPLOYMENT','LE-DEMO-GROUP',TRUE,'PRIMARY','ACTIVE',1,'2024-01-01T00:00:00Z','infinity',now(),'infinity','SEED','SEED'),
  ('ASG-GOLDEN-AGENT','T-DEMO','P-GOLDEN-AGENT','OU-PLANTA',NULL,'EMPLOYMENT','LE-DEMO-GROUP',TRUE,'PRIMARY','ACTIVE',1,'2024-01-01T00:00:00Z','infinity',now(),'infinity','SEED','SEED');

INSERT INTO orgauth_authz.authz_assignment_snapshot
  (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary, assignment_type,
   org_nature, record_status, valid_from, valid_to, transaction_from, transaction_to,
   source_message_id, synced_at, legal_entity_id, position_id)
SELECT tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary, assignment_type,
       org_nature, record_status, valid_from, valid_to, transaction_from, transaction_to,
       NULL, now(), legal_entity_id, position_id
  FROM orgauth_assign.assignment
 WHERE tenant_id='T-DEMO' AND assignment_id IN ('ASG-GOLDEN-DELEG','ASG-GOLDEN-AGENT')
ON CONFLICT DO NOTHING;

INSERT INTO orgauth_authz.role_assignment
  (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id, time_window,
   record_status, version_no, valid_from, valid_to, transaction_from, transaction_to,
   created_by, updated_by)
VALUES
  ('RA-GOLDEN-DELEG','T-DEMO','ROLE-PLANT-MANAGER','ASSIGNMENT','ASG-GOLDEN-DELEG',NULL,'ACTIVE',1,'2024-01-01T00:00:00Z','infinity',now(),'infinity','SEED','SEED'),
  ('RA-GOLDEN-AGENT','T-DEMO','ROLE-AI-AGENT','ASSIGNMENT','ASG-GOLDEN-AGENT',NULL,'ACTIVE',1,'2024-01-01T00:00:00Z','infinity',now(),'infinity','SEED','SEED');

INSERT INTO orgauth_authz.agent_delegation
  (delegation_id, tenant_id, agent_id, on_behalf_of, acting_assignment_id, granted_by, reason,
   valid_from, valid_to, transaction_from, transaction_to, status)
VALUES
  ('DLG-GOLDEN','T-DEMO','P-GOLDEN-AGENT','P-GOLDEN-DELEG','ASG-GOLDEN-DELEG','P-DEMO-001',
   '黄金用例 H7：单任职委托','2024-01-01T00:00:00Z','infinity',now(),'infinity','ACTIVE');

INSERT INTO orgauth_authz.quota_policy
  (quota_policy_id, tenant_id, principal, action_code, tool_name, window_kind, limit_amount,
   is_active, created_by, updated_by)
VALUES
  ('QP-GOLDEN-AGENT-DAY','T-DEMO','P-GOLDEN-AGENT','tool:call','mail.send','DAY',5,TRUE,'SEED','SEED');

DO $do$
DECLARE n INT;
BEGIN
  SELECT count(*) INTO n FROM orgauth_assign.assignment
   WHERE tenant_id='T-DEMO' AND party_id IN ('P-GOLDEN-DELEG','P-GOLDEN-AGENT')
     AND valid_to='infinity' AND record_status='ACTIVE';
  IF n <> 2 THEN RAISE EXCEPTION '黄金用例主体应有 2 条唯一在岗任职，实际 %', n; END IF;
  SELECT count(*) INTO n FROM orgauth_authz.agent_delegation
   WHERE tenant_id='T-DEMO' AND delegation_id='DLG-GOLDEN' AND status='ACTIVE';
  IF n <> 1 THEN RAISE EXCEPTION '委托缺失'; END IF;
  RAISE NOTICE 'golden-agent-fixture 就绪：P-GOLDEN-AGENT 代 P-GOLDEN-DELEG';
END $do$;
