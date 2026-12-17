-- =============================================================================
-- OrgAuth· orgauth_core · V2
-- 依据：冻结包 §2 通用字段 / §3 逐表结构 / §4 枚举 / §5 唯一约束 U03,U08,U09,U10,U14
--       §7 索引 I11 / §9.3 RLS 豁免清单（tenant、module_registry）
-- 说明：本文件仅建表 / 约束 / 索引 / 中文注释；RLS 与授权在 V7__rls.sql
-- 幂等：CREATE TABLE / INDEX IF NOT EXISTS，可重复执行（首次创建生效）
-- =============================================================================

SET search_path = orgauth_core, public;

-- -----------------------------------------------------------------------------
-- CORE-01 · tenant 租户（集团）表
--   非时态；§9.3 规定本表不开 RLS（按 tenant_id 过滤自身会死锁），改为只读授权
--   policy_version 为 B8 策略版本号：任何 role_* 写入必须同事务 +1
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.tenant (
    tenant_id       VARCHAR(32)  NOT NULL,
    tenant_name     VARCHAR(200) NOT NULL,
    policy_version  BIGINT       NOT NULL DEFAULT 1,
    license_status  VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    is_active       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_tenant PRIMARY KEY (tenant_id),
    CONSTRAINT ck_tenant_license_status CHECK (license_status IN ('ACTIVE', 'EXPIRED', 'SUSPENDED')),
    CONSTRAINT ck_tenant_policy_version CHECK (policy_version >= 1),
    CONSTRAINT ck_tenant_name_not_blank CHECK (btrim(tenant_name) <> '')
);

COMMENT ON TABLE orgauth_core.tenant IS '租户（集团）表：平台级隔离根，非时态；license_status 控制可用性，policy_version 供 SDK 快照版本对账';
COMMENT ON COLUMN orgauth_core.tenant.tenant_id      IS '租户ID（雪花ID转字符串，主键，全局唯一，不可修改）';
COMMENT ON COLUMN orgauth_core.tenant.tenant_name    IS '租户（集团）名称，可修改';
COMMENT ON COLUMN orgauth_core.tenant.policy_version IS '权限策略版本号：role_*/role_permission/role_scope_policy/role_assignment 写入后必须同事务 +1，/check 响应回带（B8）';
COMMENT ON COLUMN orgauth_core.tenant.license_status IS '授权状态枚举：ACTIVE-正常 / EXPIRED-已过期 / SUSPENDED-已暂停（租户不物理删除）';
COMMENT ON COLUMN orgauth_core.tenant.is_active      IS '是否启用：FALSE 表示租户整体停用，仅系统可写';
COMMENT ON COLUMN orgauth_core.tenant.created_by     IS '创建人ID（人员/SYSTEM）';
COMMENT ON COLUMN orgauth_core.tenant.created_at     IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.tenant.updated_by     IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_core.tenant.updated_at     IS '最后修改时间（仅排障用）';

-- -----------------------------------------------------------------------------
-- CORE-02 · legal_entity 法人主体表
--   D-3 决议：不做时态，法人信息变更走 audit_log
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.legal_entity (
    legal_entity_id VARCHAR(32)  NOT NULL,
    tenant_id       VARCHAR(32)  NOT NULL,
    legal_name      VARCHAR(200) NOT NULL,
    tax_no          VARCHAR(64)  NULL,
    is_active       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_legal_entity PRIMARY KEY (legal_entity_id),
    CONSTRAINT fk_legal_entity_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_legal_entity_name_not_blank CHECK (btrim(legal_name) <> '')
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_legal_entity_tax_no
    ON orgauth_core.legal_entity (tenant_id, tax_no)
    WHERE tax_no IS NOT NULL;

COMMENT ON TABLE orgauth_core.legal_entity IS '法人主体表：发薪/签约主体，非时态；虚拟域组织不得挂法人（硬约束 2）';
COMMENT ON COLUMN orgauth_core.legal_entity.legal_entity_id IS '法人主体ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_core.legal_entity.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_core.legal_entity.legal_name       IS '公司名称（营业执照全称），可修改';
COMMENT ON COLUMN orgauth_core.legal_entity.tax_no           IS '统一社会信用代码，仅财务角色可修改，租户内唯一';
COMMENT ON COLUMN orgauth_core.legal_entity.is_active        IS '是否启用：撤销用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_core.legal_entity.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_core.legal_entity.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.legal_entity.updated_by       IS '最后修改人ID';
COMMENT ON COLUMN orgauth_core.legal_entity.updated_at       IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- CORE-03 · party 人员主体表
--   D-3 决议：不做时态（改名/换证走 audit_log）；U03 同编码代表同一自然人
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.party (
    party_id     VARCHAR(32)  NOT NULL,
    tenant_id    VARCHAR(32)  NOT NULL,
    party_code   VARCHAR(64)  NOT NULL,
    party_type   VARCHAR(16)  NOT NULL DEFAULT 'PERSON',
    name         VARCHAR(200) NOT NULL,
    id_card_no   VARCHAR(512) NULL,
    is_active    BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by   VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by   VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_party PRIMARY KEY (party_id),
    CONSTRAINT fk_party_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_party_type CHECK (party_type IN ('PERSON', 'EXTERNAL')),
    CONSTRAINT ck_party_name_not_blank CHECK (btrim(name) <> ''),
    CONSTRAINT uk_party_code UNIQUE (tenant_id, party_code),          -- U03
    CONSTRAINT ck_party_code_not_blank CHECK (btrim(party_code) <> '')
);

CREATE INDEX IF NOT EXISTS idx_party_name
    ON orgauth_core.party (tenant_id, name);

CREATE INDEX IF NOT EXISTS idx_party_name_trgm
    ON orgauth_core.party USING gin (name gin_trgm_ops);

COMMENT ON TABLE orgauth_core.party IS '人员主体表：自然人与外部用工（劳务/顾问/外包），非时态；U03 (tenant_id, party_code) 唯一';
COMMENT ON COLUMN orgauth_core.party.party_id   IS '人员主体ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_core.party.tenant_id  IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_core.party.party_code IS '人员编码：同编码代表同一自然人，租户内唯一且永不复用（U03）';
COMMENT ON COLUMN orgauth_core.party.party_type IS '主体类型枚举：PERSON-自然人 / EXTERNAL-外部用工（劳务、顾问、外包）';
COMMENT ON COLUMN orgauth_core.party.name       IS '姓名/名称，可修改（历史姓名以 audit_log 留证）';
COMMENT ON COLUMN orgauth_core.party.id_card_no IS '证件号密文（pgcrypto 或应用层信封加密，禁止明文）；注销时销毁密钥实现 crypto-shredding（C19）';
COMMENT ON COLUMN orgauth_core.party.is_active  IS '是否启用：离职/停用置 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_core.party.created_by IS '创建人ID';
COMMENT ON COLUMN orgauth_core.party.created_at IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.party.updated_by IS '最后修改人ID';
COMMENT ON COLUMN orgauth_core.party.updated_at IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- CORE-04 · custom_field_schema 自定义字段定义表
--   §7 说明：ext 检索需求必须在此显式声明“可检索”，否则 ext 成为索引黑洞
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.custom_field_schema (
    field_id        VARCHAR(32)  NOT NULL,
    tenant_id       VARCHAR(32)  NOT NULL,
    entity_type     VARCHAR(32)  NOT NULL,
    field_key       VARCHAR(64)  NOT NULL,
    field_label     VARCHAR(200) NOT NULL,                        -- 文档缺失项，见交付报告
    field_type      VARCHAR(32)  NOT NULL DEFAULT 'STRING',       -- 文档缺失项，见交付报告
    validation_rule JSONB        NULL,
    is_searchable   BOOLEAN      NOT NULL DEFAULT FALSE,          -- §7 “可检索”声明的落点
    is_active       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_custom_field_schema PRIMARY KEY (field_id),
    CONSTRAINT fk_custom_field_schema_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_cfs_field_type CHECK (field_type IN ('STRING', 'NUMBER', 'BOOLEAN', 'DATE', 'JSON', 'ENUM')),
    CONSTRAINT uk_custom_field_schema UNIQUE (tenant_id, entity_type, field_key),   -- U08
    CONSTRAINT ck_cfs_validation_rule_object CHECK (validation_rule IS NULL OR jsonb_typeof(validation_rule) = 'object')
);

CREATE INDEX IF NOT EXISTS idx_cfs_entity
    ON orgauth_core.custom_field_schema (tenant_id, entity_type)
    WHERE is_active;

COMMENT ON TABLE orgauth_core.custom_field_schema IS '自定义字段定义表：ext(JSONB) 的字段级元数据与校验规则；U08 (tenant_id, entity_type, field_key) 唯一';
COMMENT ON COLUMN orgauth_core.custom_field_schema.field_id        IS '字段定义ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_core.custom_field_schema.tenant_id       IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_core.custom_field_schema.entity_type     IS '所属实体类型（ORG_UNIT/PARTY/ASSIGNMENT 等），写入后不可修改';
COMMENT ON COLUMN orgauth_core.custom_field_schema.field_key       IS '字段键名（ext JSONB 的 key），写入后不可修改';
COMMENT ON COLUMN orgauth_core.custom_field_schema.field_label     IS '字段中文显示名（表单渲染用）';
COMMENT ON COLUMN orgauth_core.custom_field_schema.field_type      IS '字段数据类型：STRING/NUMBER/BOOLEAN/DATE/JSON/ENUM';
COMMENT ON COLUMN orgauth_core.custom_field_schema.validation_rule IS '校验规则 JSONB（必填、正则、枚举候选、长度、数值区间等）';
COMMENT ON COLUMN orgauth_core.custom_field_schema.is_searchable   IS '是否可检索：TRUE 才允许在 ext 上建检索索引；FALSE 的字段不进索引（§7 索引黑洞约束）';
COMMENT ON COLUMN orgauth_core.custom_field_schema.is_active       IS '是否启用：停用用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_core.custom_field_schema.created_by      IS '创建人ID';
COMMENT ON COLUMN orgauth_core.custom_field_schema.created_at      IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.custom_field_schema.updated_by      IS '最后修改人ID';
COMMENT ON COLUMN orgauth_core.custom_field_schema.updated_at      IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- CORE-05 · module_registry 模块注册表
--   全局元数据，无 tenant_id（§9.3 豁免）；U09 module_code 全局唯一（即主键）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.module_registry (
    module_code VARCHAR(32)  NOT NULL,
    module_name VARCHAR(200) NOT NULL,
    version     VARCHAR(32)  NOT NULL DEFAULT '1.0.0',
    is_licensed BOOLEAN      NOT NULL DEFAULT FALSE,
    created_by  VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by  VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_module_registry PRIMARY KEY (module_code),          -- U09
    CONSTRAINT ck_module_code_not_blank CHECK (btrim(module_code) <> '')
);

COMMENT ON TABLE orgauth_core.module_registry IS '模块注册表：平台可授权模块清单，全局元数据（无 tenant_id，§9.3 RLS 豁免），不物理删除';
COMMENT ON COLUMN orgauth_core.module_registry.module_code IS '模块编码（主键，全局唯一，不可修改，U09）';
COMMENT ON COLUMN orgauth_core.module_registry.module_name IS '模块名称（中文显示名）';
COMMENT ON COLUMN orgauth_core.module_registry.version     IS '模块版本号（语义化版本），可修改';
COMMENT ON COLUMN orgauth_core.module_registry.is_licensed IS '平台级是否已授权该模块（租户级授权见 tenant_module_license）';
COMMENT ON COLUMN orgauth_core.module_registry.created_by  IS '创建人ID';
COMMENT ON COLUMN orgauth_core.module_registry.created_at  IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.module_registry.updated_by  IS '最后修改人ID';
COMMENT ON COLUMN orgauth_core.module_registry.updated_at  IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- CORE-06 · tenant_module_license 租户模块授权表
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.tenant_module_license (
    license_id     VARCHAR(32) NOT NULL,
    tenant_id      VARCHAR(32) NOT NULL,
    module_code    VARCHAR(32) NOT NULL,
    license_status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    expire_at      TIMESTAMPTZ NULL,
    created_by     VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by     VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_tenant_module_license PRIMARY KEY (license_id),
    CONSTRAINT fk_tml_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_tml_module FOREIGN KEY (module_code) REFERENCES orgauth_core.module_registry (module_code),
    CONSTRAINT uk_tenant_module_license UNIQUE (tenant_id, module_code),            -- U10
    CONSTRAINT ck_tml_license_status CHECK (license_status IN ('ACTIVE', 'EXPIRED', 'SUSPENDED'))
);

CREATE INDEX IF NOT EXISTS idx_tml_module
    ON orgauth_core.tenant_module_license (module_code);

COMMENT ON TABLE orgauth_core.tenant_module_license IS '租户模块授权表：租户对具体模块的 License，不物理删除；U10 (tenant_id, module_code) 唯一';
COMMENT ON COLUMN orgauth_core.tenant_module_license.license_id     IS '授权记录ID（雪花ID转字符串，主键）';
COMMENT ON COLUMN orgauth_core.tenant_module_license.tenant_id      IS '租户ID（多租户隔离字段，写入后不可修改）';
COMMENT ON COLUMN orgauth_core.tenant_module_license.module_code    IS '模块编码（关联 module_registry，写入后不可修改）';
COMMENT ON COLUMN orgauth_core.tenant_module_license.license_status IS '授权状态枚举：ACTIVE-有效 / EXPIRED-已过期 / SUSPENDED-已暂停';
COMMENT ON COLUMN orgauth_core.tenant_module_license.expire_at      IS '授权到期时间（含时区），NULL 表示永久有效';
COMMENT ON COLUMN orgauth_core.tenant_module_license.created_by     IS '创建人ID';
COMMENT ON COLUMN orgauth_core.tenant_module_license.created_at     IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.tenant_module_license.updated_by     IS '最后修改人ID';
COMMENT ON COLUMN orgauth_core.tenant_module_license.updated_at     IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- CORE-07 · audit_log 审计日志表（只追加，按保留期归档，不物理删除）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.audit_log (
    log_id         VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(32)  NOT NULL,
    operator_id    VARCHAR(32)  NULL,
    action_type    VARCHAR(64)  NOT NULL,
    entity_type    VARCHAR(32)  NULL,
    entity_id      VARCHAR(32)  NULL,
    row_diff       JSONB        NULL,
    after_snapshot JSONB        NULL,
    created_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_audit_log PRIMARY KEY (log_id),
    CONSTRAINT ck_audit_log_row_diff_object CHECK (row_diff IS NULL OR jsonb_typeof(row_diff) = 'object'),
    CONSTRAINT ck_audit_log_after_object CHECK (after_snapshot IS NULL OR jsonb_typeof(after_snapshot) = 'object')
);

CREATE INDEX IF NOT EXISTS idx_audit_log_tenant_time
    ON orgauth_core.audit_log (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_audit_log_entity
    ON orgauth_core.audit_log (entity_type, entity_id);

COMMENT ON TABLE orgauth_core.audit_log IS '审计日志表：只追加不修改；变更执行每一步必须写本表，row_diff 必含 before/after（B3 §9）';
COMMENT ON COLUMN orgauth_core.audit_log.log_id         IS '日志ID（雪花ID转字符串，主键）';
COMMENT ON COLUMN orgauth_core.audit_log.tenant_id      IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_core.audit_log.operator_id    IS '操作人ID（人员ID/SYSTEM/服务名）';
COMMENT ON COLUMN orgauth_core.audit_log.action_type    IS '动作类型（CREATE/UPDATE/CLOSE/DELETE_LOGICAL/EXECUTE_CHANGE 等）';
COMMENT ON COLUMN orgauth_core.audit_log.entity_type    IS '被操作实体类型（ORG_UNIT/ASSIGNMENT/ROLE 等）';
COMMENT ON COLUMN orgauth_core.audit_log.entity_id      IS '被操作实体ID（逻辑关联，不建外键以保证归档后可查）';
COMMENT ON COLUMN orgauth_core.audit_log.row_diff       IS '行级差异 JSONB：{"before":{...},"after":{...}}';
COMMENT ON COLUMN orgauth_core.audit_log.after_snapshot IS '操作后完整快照 JSONB（关键单据留证）';
COMMENT ON COLUMN orgauth_core.audit_log.created_by     IS '创建人ID（写入者）';
COMMENT ON COLUMN orgauth_core.audit_log.created_at     IS '创建时间（含时区），审计时间轴以本列为准';
COMMENT ON COLUMN orgauth_core.audit_log.updated_by     IS '最后修改人ID（本表只追加，正常恒等于 created_by）';
COMMENT ON COLUMN orgauth_core.audit_log.updated_at     IS '最后修改时间（本表只追加，正常恒等于 created_at）';

-- -----------------------------------------------------------------------------
-- CORE-08 · outbox_message 事务性发件箱（本地消息表，N1）
--   与业务写入同事务落库，由投递器扫描 status IN ('NEW','SENT')
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.outbox_message (
    message_id    VARCHAR(32)  NOT NULL,
    tenant_id     VARCHAR(32)  NOT NULL,
    aggregate_id  VARCHAR(32)  NOT NULL,
    event_type    VARCHAR(64)  NOT NULL,
    payload       JSONB        NOT NULL,
    status        VARCHAR(16)  NOT NULL DEFAULT 'NEW',
    retry_count   INT          NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMPTZ  NULL,
    created_by    VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by    VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_outbox_message PRIMARY KEY (message_id),
    CONSTRAINT ck_outbox_status CHECK (status IN ('NEW', 'SENT', 'ACKED', 'DEAD')),
    CONSTRAINT ck_outbox_retry_count CHECK (retry_count >= 0),
    CONSTRAINT ck_outbox_payload_object CHECK (jsonb_typeof(payload) = 'object')
);

-- U14：幂等投递（aggregate_id + event_type + payload.entity_version）
CREATE UNIQUE INDEX IF NOT EXISTS uk_outbox_message_idem
    ON orgauth_core.outbox_message (aggregate_id, event_type, (payload ->> 'entity_version'))
    WHERE payload ? 'entity_version';

-- I11：投递器拉取
CREATE INDEX IF NOT EXISTS idx_outbox_pending
    ON orgauth_core.outbox_message (status, next_retry_at)
    WHERE status IN ('NEW', 'SENT');

CREATE INDEX IF NOT EXISTS idx_outbox_aggregate
    ON orgauth_core.outbox_message (aggregate_id, created_at DESC);

COMMENT ON TABLE orgauth_core.outbox_message IS '事务性发件箱：与业务同事务写入，投递器按 (status,next_retry_at) 拉取；U14 保证同一聚合同一事件版本只发一次';
COMMENT ON COLUMN orgauth_core.outbox_message.message_id    IS '消息ID（雪花ID转字符串，主键）';
COMMENT ON COLUMN orgauth_core.outbox_message.tenant_id     IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_core.outbox_message.aggregate_id  IS '聚合根ID（同一聚合串行投递，保证事件顺序）';
COMMENT ON COLUMN orgauth_core.outbox_message.event_type    IS '事件类型（ORG.CREATED/ASSIGNMENT.MIGRATED/ROLE.GRANTED 等）';
COMMENT ON COLUMN orgauth_core.outbox_message.payload       IS '事件载荷 JSONB，必须含 entity_version（供 SDK 缓存键与幂等判定）';
COMMENT ON COLUMN orgauth_core.outbox_message.status        IS '投递状态枚举：NEW-待发 / SENT-已发 / ACKED-对端确认 / DEAD-进死信';
COMMENT ON COLUMN orgauth_core.outbox_message.retry_count   IS '重试次数（达到阈值转 DEAD 并写 dead_letter）';
COMMENT ON COLUMN orgauth_core.outbox_message.next_retry_at IS '下次重试时间（含时区），NULL 表示立即可投递';
COMMENT ON COLUMN orgauth_core.outbox_message.created_by    IS '创建人ID';
COMMENT ON COLUMN orgauth_core.outbox_message.created_at    IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.outbox_message.updated_by    IS '最后修改人ID';
COMMENT ON COLUMN orgauth_core.outbox_message.updated_at    IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- CORE-09 · dead_letter 死信队列（N1）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.dead_letter (
    dlq_id      VARCHAR(32)   NOT NULL,
    tenant_id   VARCHAR(32)   NOT NULL,
    message_id  VARCHAR(32)   NOT NULL,
    error_code  VARCHAR(64)   NULL,
    error_msg   VARCHAR(1000) NULL,
    payload     JSONB         NULL,
    resolved_by VARCHAR(32)   NULL,
    resolved_at TIMESTAMPTZ   NULL,
    created_by  VARCHAR(32)   NOT NULL DEFAULT 'SYSTEM',
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_by  VARCHAR(32)   NOT NULL DEFAULT 'SYSTEM',
    updated_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT pk_dead_letter PRIMARY KEY (dlq_id),
    CONSTRAINT ck_dead_letter_payload_object CHECK (payload IS NULL OR jsonb_typeof(payload) = 'object')
);

CREATE INDEX IF NOT EXISTS idx_dead_letter_unresolved
    ON orgauth_core.dead_letter (tenant_id, created_at DESC)
    WHERE resolved_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_dead_letter_message
    ON orgauth_core.dead_letter (message_id);

COMMENT ON TABLE orgauth_core.dead_letter IS '死信队列：outbox 重试耗尽或违反硬约束（如一人两主职）的消息，人工干预后置 resolved_at';
COMMENT ON COLUMN orgauth_core.dead_letter.dlq_id      IS '死信ID（雪花ID转字符串，主键）';
COMMENT ON COLUMN orgauth_core.dead_letter.tenant_id   IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_core.dead_letter.message_id  IS '原消息ID（逻辑关联 outbox_message）';
COMMENT ON COLUMN orgauth_core.dead_letter.error_code  IS '错误码（如 EX_PRIMARY_UNIQ_VIOLATION / NC_CONFLICT）';
COMMENT ON COLUMN orgauth_core.dead_letter.error_msg   IS '错误详情（截断至 1000 字符）';
COMMENT ON COLUMN orgauth_core.dead_letter.payload     IS '消息原始载荷 JSONB，便于重放';
COMMENT ON COLUMN orgauth_core.dead_letter.resolved_by IS '处理人ID';
COMMENT ON COLUMN orgauth_core.dead_letter.resolved_at IS '处理完成时间（含时区），NULL 表示未处理';
COMMENT ON COLUMN orgauth_core.dead_letter.created_by  IS '创建人ID';
COMMENT ON COLUMN orgauth_core.dead_letter.created_at  IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_core.dead_letter.updated_by  IS '最后修改人ID';
COMMENT ON COLUMN orgauth_core.dead_letter.updated_at  IS '最后修改时间（含时区）';
