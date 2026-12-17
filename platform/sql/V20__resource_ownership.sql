-- V20: optional resource ownership index
-- Business systems can keep their resource master; this table only stores the
-- minimum authorization context needed by /check.

CREATE TABLE IF NOT EXISTS orgauth_authz.resource_ownership (
    tenant_id       VARCHAR(32)  NOT NULL,
    resource_type   VARCHAR(64)  NOT NULL,
    resource_id     VARCHAR(128) NOT NULL,
    org_id          VARCHAR(64)  NOT NULL,
    owner_party_id  VARCHAR(32)  NULL,
    version_no      BIGINT       NOT NULL DEFAULT 1,
    updated_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_resource_ownership PRIMARY KEY (tenant_id, resource_type, resource_id)
);

CREATE INDEX IF NOT EXISTS idx_resource_ownership_org
    ON orgauth_authz.resource_ownership (tenant_id, org_id);

ALTER TABLE orgauth_authz.resource_ownership ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.resource_ownership FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_ro_tenant ON orgauth_authz.resource_ownership;
CREATE POLICY p_ro_tenant ON orgauth_authz.resource_ownership
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.resource_ownership TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.resource_ownership TO orgauth_migrator;

COMMENT ON TABLE orgauth_authz.resource_ownership
    IS '可选资源归属索引：只存授权所需的 org_id/owner_party_id，不接管业务主数据';
