-- V19: allow legal entity / position batches in the existing org import batch table
ALTER TABLE orgauth_org.import_batch DROP CONSTRAINT IF EXISTS ck_oib_type;
ALTER TABLE orgauth_org.import_batch
    ADD CONSTRAINT ck_oib_type CHECK (batch_type IN ('ORG', 'LEGAL', 'POSITION'));
