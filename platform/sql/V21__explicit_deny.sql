-- V21: explicit deny rules (minimal, party + action + optional resource scope)
CREATE TABLE IF NOT EXISTS orgauth_authz.explicit_deny_rule (
    deny_id       VARCHAR(32)  NOT NULL,
    tenant_id     VARCHAR(32)  NOT NULL,
    party_id      VARCHAR(32)  NOT NULL,
    action        VARCHAR(128) NOT NULL,
    resource_type VARCHAR(64)  NULL,
    org_id        VARCHAR(64)  NULL,
    reason        VARCHAR(200) NOT NULL,
    is_active     BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by    VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by    VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_explicit_deny PRIMARY KEY (deny_id),
    CONSTRAINT fk_edr_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_edr_action CHECK (btrim(action) <> ''),
    CONSTRAINT ck_edr_reason CHECK (btrim(reason) <> '')
);

CREATE INDEX IF NOT EXISTS idx_edr_match
    ON orgauth_authz.explicit_deny_rule (tenant_id, party_id, action, is_active);

ALTER TABLE orgauth_authz.explicit_deny_rule ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.explicit_deny_rule FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_edr_tenant ON orgauth_authz.explicit_deny_rule;
CREATE POLICY p_edr_tenant ON orgauth_authz.explicit_deny_rule
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.explicit_deny_rule TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.explicit_deny_rule TO orgauth_migrator;

COMMENT ON TABLE orgauth_authz.explicit_deny_rule
    IS '显式拒绝：优先于 ALLOW；最小支持 party + action + 可选资源类型/组织';
