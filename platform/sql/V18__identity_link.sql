-- V18: identity links (external IdP user -> orgauth party)
-- No RLS: this is a routing table read by the gateway resolver before tenant is known.
-- Access is restricted to the authz service / internal resolver endpoint.

SET search_path = orgauth_authz, orgauth_core, public;

CREATE TABLE IF NOT EXISTS orgauth_authz.identity_link (
    link_id           VARCHAR(32)  NOT NULL,
    tenant_id         VARCHAR(32)  NOT NULL,
    issuer            VARCHAR(255) NOT NULL,
    external_subject  VARCHAR(255) NULL,
    external_username VARCHAR(255) NOT NULL,
    party_id          VARCHAR(32)  NOT NULL,
    admin_role        VARCHAR(32)  NOT NULL,
    is_active         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_identity_link PRIMARY KEY (link_id),
    CONSTRAINT fk_identity_link_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_identity_link_role CHECK (admin_role IN ('auditor', 'operator', 'tenant_admin', 'platform_admin')),
    CONSTRAINT uk_identity_link_user UNIQUE (tenant_id, issuer, external_username)
);

CREATE INDEX IF NOT EXISTS idx_identity_link_lookup
    ON orgauth_authz.identity_link (issuer, external_username, is_active);

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.identity_link TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.identity_link TO orgauth_migrator;

COMMENT ON TABLE orgauth_authz.identity_link
    IS 'IdP 外部用户到OrgAuth party 的映射；网关用 issuer+username 解析，未命中则拒绝';
