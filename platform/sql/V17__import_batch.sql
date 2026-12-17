-- V17: import batch history (org + assign)
-- Batch history is append-only for rows; batch status may move to ROLLED_BACK.

SET search_path = orgauth_org, orgauth_core, public;

CREATE TABLE IF NOT EXISTS orgauth_org.import_batch (
    batch_id       VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(32)  NOT NULL,
    batch_type     VARCHAR(16)  NOT NULL,
    status         VARCHAR(16)  NOT NULL,
    total_count    INTEGER      NOT NULL,
    valid_count    INTEGER      NOT NULL,
    invalid_count  INTEGER      NOT NULL,
    file_name      VARCHAR(255) NULL,
    operator_id    VARCHAR(32)  NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    rolled_back_at TIMESTAMPTZ  NULL,
    CONSTRAINT pk_org_import_batch PRIMARY KEY (batch_id),
    CONSTRAINT fk_oib_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_oib_type CHECK (batch_type IN ('ORG')),
    CONSTRAINT ck_oib_status CHECK (status IN ('COMMITTED', 'ROLLED_BACK'))
);

CREATE TABLE IF NOT EXISTS orgauth_org.import_batch_row (
    row_id       VARCHAR(32)  NOT NULL,
    batch_id     VARCHAR(32)  NOT NULL,
    tenant_id    VARCHAR(32)  NOT NULL,
    row_no       INTEGER      NOT NULL,
    business_key VARCHAR(64)  NULL,
    entity_id    VARCHAR(32)  NULL,
    status       VARCHAR(16)  NOT NULL,
    message      VARCHAR(500) NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_org_import_batch_row PRIMARY KEY (row_id),
    CONSTRAINT fk_oibr_batch FOREIGN KEY (batch_id) REFERENCES orgauth_org.import_batch (batch_id)
);
CREATE INDEX IF NOT EXISTS idx_oibr_batch ON orgauth_org.import_batch_row (batch_id, row_no);
CREATE INDEX IF NOT EXISTS idx_oib_tenant_time ON orgauth_org.import_batch (tenant_id, created_at DESC);

ALTER TABLE orgauth_org.import_batch ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.import_batch FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_oib_tenant ON orgauth_org.import_batch;
CREATE POLICY p_oib_tenant ON orgauth_org.import_batch
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.import_batch_row ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.import_batch_row FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_oibr_tenant ON orgauth_org.import_batch_row;
CREATE POLICY p_oibr_tenant ON orgauth_org.import_batch_row
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_org.import_batch TO orgauth_app;
GRANT SELECT, INSERT ON orgauth_org.import_batch_row TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_org.import_batch TO orgauth_migrator;
GRANT SELECT, INSERT ON orgauth_org.import_batch_row TO orgauth_migrator;

-- rollback safety: org service needs read-only count of assignments on imported units
GRANT SELECT ON orgauth_assign.assignment TO orgauth_app;
GRANT SELECT ON orgauth_assign.assignment TO orgauth_migrator;

SET search_path = orgauth_assign, orgauth_core, public;

CREATE TABLE IF NOT EXISTS orgauth_assign.import_batch (
    batch_id       VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(32)  NOT NULL,
    batch_type     VARCHAR(16)  NOT NULL,
    status         VARCHAR(16)  NOT NULL,
    total_count    INTEGER      NOT NULL,
    valid_count    INTEGER      NOT NULL,
    invalid_count  INTEGER      NOT NULL,
    file_name      VARCHAR(255) NULL,
    operator_id    VARCHAR(32)  NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    rolled_back_at TIMESTAMPTZ  NULL,
    CONSTRAINT pk_assign_import_batch PRIMARY KEY (batch_id),
    CONSTRAINT fk_aib_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_aib_type CHECK (batch_type IN ('PERSON')),
    CONSTRAINT ck_aib_status CHECK (status IN ('COMMITTED', 'ROLLED_BACK'))
);

CREATE TABLE IF NOT EXISTS orgauth_assign.import_batch_row (
    row_id       VARCHAR(32)  NOT NULL,
    batch_id     VARCHAR(32)  NOT NULL,
    tenant_id    VARCHAR(32)  NOT NULL,
    row_no       INTEGER      NOT NULL,
    business_key VARCHAR(64)  NULL,
    entity_id    VARCHAR(32)  NULL,
    status       VARCHAR(16)  NOT NULL,
    message      VARCHAR(500) NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_assign_import_batch_row PRIMARY KEY (row_id),
    CONSTRAINT fk_aibr_batch FOREIGN KEY (batch_id) REFERENCES orgauth_assign.import_batch (batch_id)
);
CREATE INDEX IF NOT EXISTS idx_aibr_batch ON orgauth_assign.import_batch_row (batch_id, row_no);
CREATE INDEX IF NOT EXISTS idx_aib_tenant_time ON orgauth_assign.import_batch (tenant_id, created_at DESC);

ALTER TABLE orgauth_assign.import_batch ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_assign.import_batch FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_aib_tenant ON orgauth_assign.import_batch;
CREATE POLICY p_aib_tenant ON orgauth_assign.import_batch
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_assign.import_batch_row ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_assign.import_batch_row FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_aibr_tenant ON orgauth_assign.import_batch_row;
CREATE POLICY p_aibr_tenant ON orgauth_assign.import_batch_row
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_assign.import_batch TO orgauth_app;
GRANT SELECT, INSERT ON orgauth_assign.import_batch_row TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_assign.import_batch TO orgauth_migrator;
GRANT SELECT, INSERT ON orgauth_assign.import_batch_row TO orgauth_migrator;
