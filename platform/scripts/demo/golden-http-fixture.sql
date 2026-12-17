-- =============================================================================
-- 真库 HTTP 用例前置：H3 risk、H4 field rule、H7 agent fixture
-- 幂等；在 demo-reset → demo-seed → ai-demo-seed 之后执行。
-- 还原 H3：UPDATE orgauth_authz.tool_registry SET risk_level='MEDIUM'
--           WHERE tenant_id='T-DEMO' AND tool_name='mail.send';
-- =============================================================================
UPDATE orgauth_authz.tool_registry
   SET risk_level='MEDIUM'
 WHERE tenant_id='T-DEMO' AND tool_name='mail.send';

DELETE FROM orgauth_authz.tool_registry WHERE tenant_id='T-DEMO' AND tool_name='file.delete';
INSERT INTO orgauth_authz.tool_registry (tool_id,tenant_id,tool_name,system_name,risk_level,param_schema,is_active,created_at)
VALUES ('TOOL-GOLDEN-DELETE','T-DEMO','file.delete','GOLDEN','HIGH','{}'::jsonb,TRUE,now());

DELETE FROM orgauth_authz.field_access_rule
 WHERE tenant_id='T-DEMO' AND field_rule_id='FAR-GOLDEN-H4';

INSERT INTO orgauth_authz.field_access_rule
  (field_rule_id, tenant_id, role_id, permission_id, resource_type, field_pattern, access,
   version_no, record_status, valid_from, valid_to, transaction_from, transaction_to,
   created_by, created_at, updated_by, updated_at)
SELECT 'FAR-GOLDEN-H4','T-DEMO',r.role_id,NULL,'org','name','MASKED',1,'ACTIVE',
       '2022-01-01T00:00:00Z','infinity',now(),'infinity','SEED',now(),'SEED',now()
  FROM orgauth_authz.role r
 WHERE r.tenant_id='T-DEMO' AND r.role_code='PLANT_MANAGER';

\ir golden-agent-fixture.sql
