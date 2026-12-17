BEGIN;
DELETE FROM orgauth_core.outbox_message
 WHERE tenant_id='T-ACME'
   AND aggregate_id IN (
     SELECT a.assignment_id FROM orgauth_assign.assignment a
     JOIN orgauth_core.party p ON p.party_id=a.party_id
     WHERE p.tenant_id='T-ACME' AND p.party_code LIKE 'LOADP-%'
   );
DELETE FROM orgauth_authz.authz_assignment_snapshot
 WHERE tenant_id='T-ACME'
   AND party_id IN (SELECT party_id FROM orgauth_core.party WHERE tenant_id='T-ACME' AND party_code LIKE 'LOADP-%');
DELETE FROM orgauth_assign.assignment
 WHERE tenant_id='T-ACME'
   AND party_id IN (SELECT party_id FROM orgauth_core.party WHERE tenant_id='T-ACME' AND party_code LIKE 'LOADP-%');
DELETE FROM orgauth_core.audit_log
 WHERE tenant_id='T-ACME'
   AND entity_id IN (SELECT party_id FROM orgauth_core.party WHERE tenant_id='T-ACME' AND party_code LIKE 'LOADP-%');
DELETE FROM orgauth_core.party
 WHERE tenant_id='T-ACME' AND party_code LIKE 'LOADP-%';
DELETE FROM orgauth_assign.import_batch_row WHERE tenant_id='T-ACME' AND batch_id='378815869318475776';
DELETE FROM orgauth_assign.import_batch WHERE tenant_id='T-ACME' AND batch_id='378815869318475776';
DELETE FROM orgauth_core.audit_log WHERE tenant_id='T-ACME' AND entity_id='378815869318475776';
COMMIT;
