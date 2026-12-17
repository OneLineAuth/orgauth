-- =============================================================================
-- 批次 B 检索夹具：T-DEMO 的 kb 授权 + doc_chunk 路径重写
-- 幂等；在 retrieval-fixture.sql 之后执行（prepare-golden 已串联）。
-- =============================================================================
DELETE FROM orgauth_authz.field_access_rule
 WHERE tenant_id='T-DEMO' AND field_rule_id IN ('FAR-GOLDEN-KB-TITLE','FAR-GOLDEN-KB-CONTENT');
DELETE FROM orgauth_authz.role_permission
 WHERE tenant_id='T-DEMO' AND role_permission_id='RP-GOLDEN-KB-RETRIEVE';
DELETE FROM orgauth_authz.permission
 WHERE tenant_id='T-DEMO' AND permission_id='PM-GOLDEN-KB-RETRIEVE';
DELETE FROM orgauth_authz.resource_type
 WHERE tenant_id='T-DEMO' AND resource_type_id='RT-GOLDEN-KB';

INSERT INTO orgauth_authz.resource_type
  (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, updated_by)
VALUES ('RT-GOLDEN-KB','T-DEMO','kb','知识库','["retrieve"]'::jsonb,TRUE,'SEED','SEED');

INSERT INTO orgauth_authz.permission
  (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, updated_by)
VALUES ('PM-GOLDEN-KB-RETRIEVE','T-DEMO','RT-GOLDEN-KB','kb:retrieve','知识库-检索',TRUE,'SEED','SEED');

INSERT INTO orgauth_authz.role_permission
  (role_permission_id, tenant_id, role_id, permission_id,
   record_status, version_no, valid_from, valid_to, transaction_from, transaction_to, created_by, updated_by)
SELECT 'RP-GOLDEN-KB-RETRIEVE','T-DEMO',r.role_id,'PM-GOLDEN-KB-RETRIEVE',
       'ACTIVE',1,'2022-01-01T00:00:00Z','infinity',now(),'infinity','SEED','SEED'
  FROM orgauth_authz.role r
 WHERE r.tenant_id='T-DEMO' AND r.role_code='PLANT_MANAGER';

INSERT INTO orgauth_authz.field_access_rule
  (field_rule_id, tenant_id, role_id, permission_id, resource_type, field_pattern, access,
   version_no, record_status, valid_from, valid_to, transaction_from, transaction_to,
   created_by, created_at, updated_by, updated_at)
SELECT 'FAR-GOLDEN-KB-TITLE','T-DEMO',r.role_id,NULL,'kb','title','HIDDEN',1,'ACTIVE',
       '2022-01-01T00:00:00Z','infinity',now(),'infinity','SEED',now(),'SEED',now()
  FROM orgauth_authz.role r
 WHERE r.tenant_id='T-DEMO' AND r.role_code='PLANT_MANAGER';

INSERT INTO orgauth_authz.field_access_rule
  (field_rule_id, tenant_id, role_id, permission_id, resource_type, field_pattern, access,
   version_no, record_status, valid_from, valid_to, transaction_from, transaction_to,
   created_by, created_at, updated_by, updated_at)
SELECT 'FAR-GOLDEN-KB-CONTENT','T-DEMO',r.role_id,NULL,'kb','content','MASKED',1,'ACTIVE',
       '2022-01-01T00:00:00Z','infinity',now(),'infinity','SEED',now(),'SEED',now()
  FROM orgauth_authz.role r
 WHERE r.tenant_id='T-DEMO' AND r.role_code='PLANT_MANAGER';

-- 保持"前三高分无权、后三条低分有权"的形状
UPDATE orgauth_ai_demo.doc_chunk SET org_path='OU_GROUP.OU_PLANTB'       WHERE id IN (1,3);
UPDATE orgauth_ai_demo.doc_chunk SET org_path='OU_GROUP.OU_PLANTB.OU_B1' WHERE id=2;
UPDATE orgauth_ai_demo.doc_chunk SET org_path='OU_GROUP.OU_PLANTA'       WHERE id=4;
UPDATE orgauth_ai_demo.doc_chunk SET org_path='OU_GROUP.OU_PLANTA.OU_A1' WHERE id=5;
UPDATE orgauth_ai_demo.doc_chunk SET org_path='OU_GROUP.OU_PLANTA%'      WHERE id=6;


-- 视图归属：kb.chunk 的物理表是 orgauth_ai_demo.doc_chunk；归属取有权侧 OU-PLANTA
INSERT INTO orgauth_authz.resource_ownership
  (tenant_id, resource_type, resource_id, org_id, owner_party_id, version_no, updated_by, updated_at)
VALUES ('T-DEMO', 'kb', 'kb.chunk', 'OU-PLANTA', NULL, 1, 'SEED', now())
ON CONFLICT (tenant_id, resource_type, resource_id)
DO UPDATE SET org_id = EXCLUDED.org_id, updated_by = 'SEED', updated_at = now();
DO $do$
DECLARE n INT;
BEGIN
  SELECT count(*) INTO n FROM orgauth_authz.permission
   WHERE tenant_id='T-DEMO' AND permission_code='kb:retrieve';
  IF n <> 1 THEN RAISE EXCEPTION 'kb:retrieve 权限缺失'; END IF;
  SELECT count(*) INTO n FROM orgauth_ai_demo.doc_chunk;
  IF n <> 6 THEN RAISE EXCEPTION 'doc_chunk 应有 6 行，实际 %', n; END IF;
  RAISE NOTICE 'golden-retrieval-fixture 就绪';
END $do$;
