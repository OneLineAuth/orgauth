-- =============================================================================
-- V15 · authz 快照表（TD-007 第一阶段）
--
-- 目的：把 authz 运行期对 orgauth_assign.assignment / orgauth_org.org_hierarchy
--       的跨 schema 读，逐步改成"只读本 schema 的行版本快照"。
--
-- 本迁移只建表，不切读路径：
--   - 保持双时态列（valid/tx 两轴），历史时点查询语义不变；
--   - 不建跨 schema 外键（快照与源表解耦，靠 outbox 事件 + 对账保证一致）；
--   - 只追加/更新快照行，不物理删除（与全平台"禁止物理 DELETE"一致）。
--
-- 读路径切换、outbox 消费者、回填见：
--   platform/docs/契约/authz跨schema读_TD-007_设计_v1.0.md
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- 1. authz_assignment_snapshot：任职行版本镜像
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_assignment_snapshot (
    tenant_id         VARCHAR(32) NOT NULL,
    assignment_id     VARCHAR(32) NOT NULL,
    version_no        INT         NOT NULL,
    party_id          VARCHAR(32) NOT NULL,
    org_unit_id       VARCHAR(32) NOT NULL,
    is_primary        BOOLEAN     NOT NULL,
    assignment_type   VARCHAR(16) NOT NULL,
    org_nature        VARCHAR(16) NOT NULL,
    record_status     VARCHAR(16) NOT NULL,
    valid_from        TIMESTAMPTZ NOT NULL,
    valid_to          TIMESTAMPTZ NOT NULL,
    transaction_from  TIMESTAMPTZ NOT NULL,
    transaction_to    TIMESTAMPTZ NOT NULL,
    source_message_id VARCHAR(32) NULL,
    synced_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_aas PRIMARY KEY (tenant_id, assignment_id, version_no),
    CONSTRAINT fk_aas_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_aas_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_aas_tx CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_aas_version CHECK (version_no >= 1),
    CONSTRAINT ck_aas_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'))
);

CREATE INDEX IF NOT EXISTS idx_aas_party
    ON orgauth_authz.authz_assignment_snapshot (tenant_id, party_id, transaction_to);
CREATE INDEX IF NOT EXISTS idx_aas_org
    ON orgauth_authz.authz_assignment_snapshot (tenant_id, org_unit_id);
CREATE INDEX IF NOT EXISTS idx_aas_tx_range
    ON orgauth_authz.authz_assignment_snapshot
    USING gist (tenant_id, tstzrange(valid_from, valid_to));

COMMENT ON TABLE orgauth_authz.authz_assignment_snapshot
    IS 'TD-007：assignment 行版本快照；/check 与 /auth/me 切读后不再跨 schema 读 assign';
COMMENT ON COLUMN orgauth_authz.authz_assignment_snapshot.source_message_id
    IS '产生本行的 outbox message_id（用于对账/排障，可为空）';

-- -----------------------------------------------------------------------------
-- 2. authz_org_path_snapshot：组织层级 path 行版本镜像
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_org_path_snapshot (
    tenant_id         VARCHAR(32) NOT NULL,
    hierarchy_id      VARCHAR(32) NOT NULL,
    version_no        INT         NOT NULL,
    view_id           VARCHAR(32) NOT NULL,
    parent_id         VARCHAR(32) NULL,
    child_id          VARCHAR(32) NOT NULL,
    path              ltree       NOT NULL,
    depth             INT         NOT NULL,
    record_status     VARCHAR(16) NOT NULL,
    valid_from        TIMESTAMPTZ NOT NULL,
    valid_to          TIMESTAMPTZ NOT NULL,
    transaction_from  TIMESTAMPTZ NOT NULL,
    transaction_to    TIMESTAMPTZ NOT NULL,
    source_message_id VARCHAR(32) NULL,
    synced_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_aops PRIMARY KEY (tenant_id, hierarchy_id, version_no),
    CONSTRAINT fk_aops_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_aops_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_aops_tx CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_aops_version CHECK (version_no >= 1),
    CONSTRAINT ck_aops_depth CHECK (depth >= 1),
    CONSTRAINT ck_aops_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'))
);

CREATE INDEX IF NOT EXISTS idx_aops_child
    ON orgauth_authz.authz_org_path_snapshot (tenant_id, view_id, child_id, transaction_to);
CREATE INDEX IF NOT EXISTS idx_aops_path
    ON orgauth_authz.authz_org_path_snapshot USING gist (path);

COMMENT ON TABLE orgauth_authz.authz_org_path_snapshot
    IS 'TD-007：org_hierarchy path 行版本快照；用于 /check 的 ORG_TREE row_filters 与角色范围孤儿判断';

-- -----------------------------------------------------------------------------
-- 3. authz_snapshot_watermark：消费水位（滞后判定/对账）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_snapshot_watermark (
    tenant_id       VARCHAR(32) NOT NULL,
    stream          VARCHAR(32) NOT NULL,
    last_message_id VARCHAR(32) NULL,
    last_event_at   TIMESTAMPTZ NULL,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_asw PRIMARY KEY (tenant_id, stream),
    CONSTRAINT fk_asw_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_asw_stream CHECK (stream IN ('ASSIGNMENT', 'ORG_PATH'))
);

COMMENT ON TABLE orgauth_authz.authz_snapshot_watermark
    IS 'TD-007：快照消费水位；/check 据此判断 SNAPSHOT_STALE（不静默回退跨 schema）';

-- -----------------------------------------------------------------------------
-- 4. RLS（与其它业务表一致：ENABLE + FORCE）
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.authz_assignment_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_assignment_snapshot FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_aas_tenant ON orgauth_authz.authz_assignment_snapshot;
CREATE POLICY p_aas_tenant ON orgauth_authz.authz_assignment_snapshot
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.authz_org_path_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_org_path_snapshot FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_aops_tenant ON orgauth_authz.authz_org_path_snapshot;
CREATE POLICY p_aops_tenant ON orgauth_authz.authz_org_path_snapshot
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.authz_snapshot_watermark ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_snapshot_watermark FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_asw_tenant ON orgauth_authz.authz_snapshot_watermark;
CREATE POLICY p_asw_tenant ON orgauth_authz.authz_snapshot_watermark
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- -----------------------------------------------------------------------------
-- 5. 授权：本地 profile 用 orgauth_migrator，生产用 orgauth_app（TD-006 教训）
--    不授 DELETE/TRUNCATE：快照只追加/更新，不物理删除。
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_assignment_snapshot TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_assignment_snapshot TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_org_path_snapshot TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_org_path_snapshot TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_snapshot_watermark TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_snapshot_watermark TO orgauth_migrator;
