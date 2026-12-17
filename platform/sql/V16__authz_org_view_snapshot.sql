-- =============================================================================
-- V16 · authz 组织视图快照（TD-007 四步编排）
--
-- 目的：authz 的 /auth/me 与角色范围管理还需要 view_code/view_name；
-- 切读后不能再 JOIN orgauth_org.org_view_definition。视图定义是低频参考数据，
-- 用一张按租户的快照表承载，由 TD-007 回填/后续事件刷新。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

CREATE TABLE IF NOT EXISTS orgauth_authz.authz_org_view_snapshot (
    tenant_id         VARCHAR(32)  NOT NULL,
    view_id           VARCHAR(32)  NOT NULL,
    view_code         VARCHAR(64)  NOT NULL,
    view_name         VARCHAR(200) NOT NULL,
    is_active         BOOLEAN      NOT NULL,
    source_message_id VARCHAR(32)  NULL,
    synced_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_aovs PRIMARY KEY (tenant_id, view_id),
    CONSTRAINT fk_aovs_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id)
);

CREATE INDEX IF NOT EXISTS idx_aovs_code
    ON orgauth_authz.authz_org_view_snapshot (tenant_id, view_code);

COMMENT ON TABLE orgauth_authz.authz_org_view_snapshot
    IS 'TD-007：org_view_definition 的 authz 本地快照；/auth/me 与范围策略管理切读后不再跨 schema';

ALTER TABLE orgauth_authz.authz_org_view_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_org_view_snapshot FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_aovs_tenant ON orgauth_authz.authz_org_view_snapshot;
CREATE POLICY p_aovs_tenant ON orgauth_authz.authz_org_view_snapshot
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_org_view_snapshot TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_org_view_snapshot TO orgauth_migrator;
