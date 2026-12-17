-- =============================================================================
-- OrgAuth· orgauth_int · V6
-- 依据：冻结包 §3.2 非时态表 / §5 U13 / §4 sync_status 枚举 / 架构文档 v1.3 §6.4（NC 单向同步）
-- 说明：目录名为 integration，schema 名为 orgauth_int（ADR-005）
-- 幂等：CREATE TABLE / INDEX IF NOT EXISTS
-- =============================================================================

SET search_path = orgauth_int, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- INTEG-01 · integration_mapping 三方系统映射表（非时态）
--   OrgAuth为主数据源，NC 单向同步；local_id ↔ external_id 一对一，U13 防重复映射
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_int.integration_mapping (
    mapping_id      VARCHAR(32)  NOT NULL,
    tenant_id       VARCHAR(32)  NOT NULL,
    external_system VARCHAR(64)  NOT NULL,
    local_type      VARCHAR(32)  NOT NULL DEFAULT 'ORG',
    local_id        VARCHAR(32)  NOT NULL,
    external_id     VARCHAR(128) NOT NULL,
    sync_status     VARCHAR(16)  NOT NULL DEFAULT 'NEW',
    last_synced_at  TIMESTAMPTZ  NULL,
    created_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_integration_mapping PRIMARY KEY (mapping_id),
    CONSTRAINT fk_im_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT uk_integration_mapping UNIQUE (tenant_id, external_system, local_id),   -- U13
    CONSTRAINT ck_im_local_type CHECK (local_type IN ('ORG', 'PARTY', 'POSITION', 'LEGAL_ENTITY', 'ROLE')),
    CONSTRAINT ck_im_sync_status CHECK (sync_status IN ('NEW', 'SENT', 'ACKED', 'DEAD'))
);

CREATE INDEX IF NOT EXISTS idx_im_external
    ON orgauth_int.integration_mapping (tenant_id, external_system, external_id);

CREATE INDEX IF NOT EXISTS idx_im_pending
    ON orgauth_int.integration_mapping (sync_status, updated_at)
    WHERE sync_status IN ('NEW', 'SENT');

COMMENT ON TABLE orgauth_int.integration_mapping IS '三方系统映射表：OrgAuth主数据与 NC/BIP 等外部系统 ID 的映射，非时态；U13 (tenant_id, external_system, local_id) 唯一';
COMMENT ON COLUMN orgauth_int.integration_mapping.mapping_id      IS '映射ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_int.integration_mapping.tenant_id       IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_int.integration_mapping.external_system IS '外部系统标识（如 NC、BIP、SAP），写入即锁定';
COMMENT ON COLUMN orgauth_int.integration_mapping.local_type      IS '本地实体类型枚举：ORG/PARTY/POSITION/LEGAL_ENTITY/ROLE（区分同名 local_id，冻结包缺此列）';
COMMENT ON COLUMN orgauth_int.integration_mapping.local_id        IS 'OrgAuth侧实体ID，写入即锁定';
COMMENT ON COLUMN orgauth_int.integration_mapping.external_id     IS '外部系统侧编码/主键，可修改（对端重编码时更新）';
COMMENT ON COLUMN orgauth_int.integration_mapping.sync_status     IS '同步状态枚举：NEW-待发 / SENT-已发 / ACKED-对端确认 / DEAD-进死信（CHANGED/CONFLICT 由 outbox 事件表达）';
COMMENT ON COLUMN orgauth_int.integration_mapping.last_synced_at  IS '最近一次同步成功时间（含时区）';
COMMENT ON COLUMN orgauth_int.integration_mapping.created_by      IS '创建人ID';
COMMENT ON COLUMN orgauth_int.integration_mapping.created_at      IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_int.integration_mapping.updated_by      IS '最后修改人ID';
COMMENT ON COLUMN orgauth_int.integration_mapping.updated_at      IS '最后修改时间（含时区）';
