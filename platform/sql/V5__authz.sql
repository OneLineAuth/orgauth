-- =============================================================================
-- OrgAuth· orgauth_authz · V5
-- 依据：冻结包 §3.1 时态表（role_permission / role_scope_policy / role_assignment）
--       §3.2 非时态表（resource_type / permission / role / scope_policy）
--       §4 枚举 / §5 U04,U05,U06 / §7 I05,I14 / §9.3 + §10 决策日志按月分区
-- 分区：authz_decision_log PARTITION BY RANGE (created_at)，按自然月分区，冷分区直接 DROP
-- 幂等：CREATE TABLE / INDEX IF NOT EXISTS
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, orgauth_org, public;

-- -----------------------------------------------------------------------------
-- AUTHZ-01 · resource_type 资源类型表（非时态，直接覆盖）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.resource_type (
    resource_type_id VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    resource_code    VARCHAR(64)  NOT NULL,
    resource_name    VARCHAR(200) NOT NULL,
    action_list      JSONB        NOT NULL DEFAULT '[]'::jsonb,
    is_active        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_resource_type PRIMARY KEY (resource_type_id),
    CONSTRAINT fk_resource_type_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT uk_resource_type UNIQUE (tenant_id, resource_code),             -- U06
    CONSTRAINT ck_resource_type_action_list CHECK (jsonb_typeof(action_list) = 'array'),
    CONSTRAINT ck_resource_type_code_not_blank CHECK (btrim(resource_code) <> '')
);

COMMENT ON TABLE orgauth_authz.resource_type IS '资源类型表：一类业务资源（order/user_profile/report_finance 等），非时态；U06 (tenant_id, resource_code) 唯一';
COMMENT ON COLUMN orgauth_authz.resource_type.resource_type_id IS '资源类型ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_authz.resource_type.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.resource_type.resource_code    IS '资源编码（如 order、user_profile），租户内唯一且不可修改（U06）';
COMMENT ON COLUMN orgauth_authz.resource_type.resource_name    IS '资源名称（中文显示名）';
COMMENT ON COLUMN orgauth_authz.resource_type.action_list      IS '该资源支持的动作清单 JSON 数组（如 ["create","read","update","delete"]），可修改';
COMMENT ON COLUMN orgauth_authz.resource_type.is_active        IS '是否启用：停用用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_authz.resource_type.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_authz.resource_type.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_authz.resource_type.updated_by       IS '最后修改人ID';
COMMENT ON COLUMN orgauth_authz.resource_type.updated_at       IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- AUTHZ-02 · permission 功能权限项表（非时态）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.permission (
    permission_id    VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    resource_type_id VARCHAR(32)  NOT NULL,
    permission_code  VARCHAR(128) NOT NULL,
    permission_name  VARCHAR(200) NOT NULL,
    is_active        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_permission PRIMARY KEY (permission_id),
    CONSTRAINT fk_permission_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_permission_resource_type FOREIGN KEY (resource_type_id) REFERENCES orgauth_authz.resource_type (resource_type_id),
    CONSTRAINT uk_permission UNIQUE (tenant_id, permission_code),               -- U05
    CONSTRAINT ck_permission_code_format CHECK (permission_code LIKE '%:%'),
    CONSTRAINT ck_permission_code_not_blank CHECK (btrim(permission_code) <> '')
);

CREATE INDEX IF NOT EXISTS idx_permission_resource_type
    ON orgauth_authz.permission (tenant_id, resource_type_id);

COMMENT ON TABLE orgauth_authz.permission IS '功能权限项表：resource:action 形式的原子权限，非时态；U05 (tenant_id, permission_code) 唯一';
COMMENT ON COLUMN orgauth_authz.permission.permission_id    IS '权限项ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_authz.permission.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.permission.resource_type_id IS '所属资源类型ID，写入后不可修改';
COMMENT ON COLUMN orgauth_authz.permission.permission_code  IS '权限编码（resource:action，如 order:delete），租户内唯一且不可修改（U05）';
COMMENT ON COLUMN orgauth_authz.permission.permission_name  IS '权限名称（中文显示名），可修改';
COMMENT ON COLUMN orgauth_authz.permission.is_active        IS '是否启用：停用用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_authz.permission.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_authz.permission.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_authz.permission.updated_by       IS '最后修改人ID';
COMMENT ON COLUMN orgauth_authz.permission.updated_at       IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- AUTHZ-03 · role 角色表（非时态）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.role (
    role_id    VARCHAR(32)  NOT NULL,
    tenant_id  VARCHAR(32)  NOT NULL,
    role_code  VARCHAR(64)  NOT NULL,
    role_name  VARCHAR(200) NOT NULL,
    scope_type VARCHAR(16)  NOT NULL DEFAULT 'ORG',
    is_active  BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_role PRIMARY KEY (role_id),
    CONSTRAINT fk_role_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT uk_role UNIQUE (tenant_id, role_code),                          -- U04
    CONSTRAINT ck_role_scope_type CHECK (scope_type IN ('GLOBAL', 'ORG', 'VIRTUAL_ORG')),
    CONSTRAINT ck_role_code_not_blank CHECK (btrim(role_code) <> '')
);

COMMENT ON TABLE orgauth_authz.role IS '角色表：功能权限与数据范围的集合，非时态；U04 (tenant_id, role_code) 唯一';
COMMENT ON COLUMN orgauth_authz.role.role_id    IS '角色ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_authz.role.tenant_id  IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.role.role_code  IS '角色编码，租户内唯一且不可修改（U04）';
COMMENT ON COLUMN orgauth_authz.role.role_name  IS '角色名称（中文显示名），可修改';
COMMENT ON COLUMN orgauth_authz.role.scope_type IS '角色范围类型枚举：GLOBAL-全局 / ORG-组织 / VIRTUAL_ORG-虚拟组织（改类型需评估）；VIRTUAL_ORG 时成员失效须级联失效 role_assignment';
COMMENT ON COLUMN orgauth_authz.role.is_active  IS '是否启用：停用用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_authz.role.created_by IS '创建人ID';
COMMENT ON COLUMN orgauth_authz.role.created_at IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_authz.role.updated_by IS '最后修改人ID';
COMMENT ON COLUMN orgauth_authz.role.updated_at IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- AUTHZ-04 · role_permission 角色-功能权限关系表（时态）
--   关系只有“存在/不存在”，业务无可变列；冻结包未给主键，补 role_permission_id
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.role_permission (
    role_permission_id VARCHAR(32) NOT NULL,
    tenant_id          VARCHAR(32) NOT NULL,
    role_id            VARCHAR(32) NOT NULL,
    permission_id      VARCHAR(32) NOT NULL,
    record_status      VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    version_no         INT         NOT NULL DEFAULT 1,
    valid_from         TIMESTAMPTZ NOT NULL,
    valid_to           TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from   TIMESTAMPTZ NOT NULL DEFAULT now(),
    transaction_to     TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by         VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by         VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_role_permission PRIMARY KEY (role_permission_id, version_no),
    CONSTRAINT fk_rp_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_rp_role FOREIGN KEY (role_id) REFERENCES orgauth_authz.role (role_id),
    CONSTRAINT fk_rp_permission FOREIGN KEY (permission_id) REFERENCES orgauth_authz.permission (permission_id),
    CONSTRAINT ck_rp_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_rp_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_rp_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_rp_version CHECK (version_no >= 1)
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_role_permission_current
    ON orgauth_authz.role_permission (role_id, permission_id)
    WHERE transaction_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_role_permission_as_of
    ON orgauth_authz.role_permission (tenant_id, valid_from, valid_to);

COMMENT ON TABLE orgauth_authz.role_permission IS '角色-功能权限关系表（双时态）：必须做 Bitemporal 以追溯历史权限；同一角色同一权限当前态唯一';
COMMENT ON COLUMN orgauth_authz.role_permission.role_permission_id IS '关系ID（雪花ID转字符串，业务主键之一；冻结包未定义，本脚本补齐）';
COMMENT ON COLUMN orgauth_authz.role_permission.tenant_id          IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.role_permission.role_id            IS '角色ID，写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_permission.permission_id      IS '权限项ID，写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_permission.record_status      IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_authz.role_permission.version_no         IS '实体版本号（从 1 递增）';
COMMENT ON COLUMN orgauth_authz.role_permission.valid_from         IS '授权生效时间（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_authz.role_permission.valid_to           IS '授权失效时间（含时区，infinity 表示至今）；回收只闭合本列';
COMMENT ON COLUMN orgauth_authz.role_permission.transaction_from   IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_authz.role_permission.transaction_to     IS '系统记录时间止（含时区，infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_authz.role_permission.created_by         IS '创建人ID';
COMMENT ON COLUMN orgauth_authz.role_permission.created_at         IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_authz.role_permission.updated_by         IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_authz.role_permission.updated_at         IS '最后修改时间（含时区，仅排障用）';

-- -----------------------------------------------------------------------------
-- AUTHZ-05 · scope_policy 数据范围策略表（非时态）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.scope_policy (
    policy_id        VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    policy_name      VARCHAR(200) NOT NULL,
    scope_rule_type  VARCHAR(24)  NOT NULL,
    scope_rule_value JSONB        NOT NULL DEFAULT '{}'::jsonb,
    view_id          VARCHAR(32)  NULL,
    is_active        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_scope_policy PRIMARY KEY (policy_id),
    CONSTRAINT fk_scope_policy_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_scope_policy_view FOREIGN KEY (view_id) REFERENCES orgauth_org.org_view_definition (view_id),
    CONSTRAINT ck_scope_policy_rule_type CHECK (scope_rule_type IN ('SELF', 'ORG_TREE', 'CUSTOM_EXPRESSION', 'ALL')),
    CONSTRAINT ck_scope_policy_value_object CHECK (jsonb_typeof(scope_rule_value) = 'object')
);

CREATE INDEX IF NOT EXISTS idx_scope_policy_org_unit
    ON orgauth_authz.scope_policy ((scope_rule_value ->> 'org_unit_id'))
    WHERE scope_rule_type = 'ORG_TREE';

COMMENT ON TABLE orgauth_authz.scope_policy IS '数据范围策略表：SELF/ORG_TREE/CUSTOM_EXPRESSION/ALL 四类范围规则，非时态；ORG_TREE 指向被撤节点须阻断变更（B3 R08）';
COMMENT ON COLUMN orgauth_authz.scope_policy.policy_id        IS '策略ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_authz.scope_policy.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.scope_policy.policy_name      IS '策略名称（中文显示名）';
COMMENT ON COLUMN orgauth_authz.scope_policy.scope_rule_type  IS '范围规则类型枚举：SELF-本人 / ORG_TREE-组织子树 / CUSTOM_EXPRESSION-自定义表达式 / ALL-全部；改类型=新建';
COMMENT ON COLUMN orgauth_authz.scope_policy.scope_rule_value IS '规则参数 JSONB（ORG_TREE: {"org_unit_id":"OU-A"}；CUSTOM_EXPRESSION: {"expr":"..."}）';
COMMENT ON COLUMN orgauth_authz.scope_policy.view_id          IS '所属架构视图ID（可空，为空表示全视图生效）';
COMMENT ON COLUMN orgauth_authz.scope_policy.is_active        IS '是否启用：停用用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_authz.scope_policy.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_authz.scope_policy.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_authz.scope_policy.updated_by       IS '最后修改人ID';
COMMENT ON COLUMN orgauth_authz.scope_policy.updated_at       IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- AUTHZ-06 · role_scope_policy 角色-范围策略关系表（时态）
--   permission_id 可空：为空表示该策略作用于角色的全部权限
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.role_scope_policy (
    role_scope_policy_id VARCHAR(32) NOT NULL,
    tenant_id            VARCHAR(32) NOT NULL,
    role_id              VARCHAR(32) NOT NULL,
    policy_id            VARCHAR(32) NOT NULL,
    permission_id        VARCHAR(32) NULL,
    record_status        VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    version_no           INT         NOT NULL DEFAULT 1,
    valid_from           TIMESTAMPTZ NOT NULL,
    valid_to             TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from     TIMESTAMPTZ NOT NULL DEFAULT now(),
    transaction_to       TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by           VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by           VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_role_scope_policy PRIMARY KEY (role_scope_policy_id, version_no),
    CONSTRAINT fk_rsp_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_rsp_role FOREIGN KEY (role_id) REFERENCES orgauth_authz.role (role_id),
    CONSTRAINT fk_rsp_policy FOREIGN KEY (policy_id) REFERENCES orgauth_authz.scope_policy (policy_id),
    CONSTRAINT fk_rsp_permission FOREIGN KEY (permission_id) REFERENCES orgauth_authz.permission (permission_id),
    CONSTRAINT ck_rsp_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_rsp_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_rsp_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_rsp_version CHECK (version_no >= 1)
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_role_scope_policy_current
    ON orgauth_authz.role_scope_policy (role_id, policy_id, COALESCE(permission_id, '*'))
    WHERE transaction_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_role_scope_policy_as_of
    ON orgauth_authz.role_scope_policy (tenant_id, valid_from, valid_to);

COMMENT ON TABLE orgauth_authz.role_scope_policy IS '角色-数据范围策略关系表（双时态）：多视图范围遵循并集（防漏权）；permission_id 为空表示作用于角色全部权限';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.role_scope_policy_id IS '关系ID（雪花ID转字符串，业务主键之一；冻结包未定义，本脚本补齐）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.tenant_id            IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.role_id              IS '角色ID，写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.policy_id            IS '数据范围策略ID，写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.permission_id        IS '限定权限项ID（可空＝该角色全部权限）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.record_status        IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.version_no           IS '实体版本号（从 1 递增）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.valid_from           IS '生效时间（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.valid_to             IS '失效时间（含时区，infinity 表示至今）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.transaction_from     IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.transaction_to       IS '系统记录时间止（含时区，infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.created_by           IS '创建人ID';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.created_at           IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.updated_by           IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_authz.role_scope_policy.updated_at           IS '最后修改时间（含时区，仅排障用）';

-- -----------------------------------------------------------------------------
-- AUTHZ-07 · role_assignment 角色分配表（时态）
--   载体：ASSIGNMENT / ORG_MEMBERSHIP；v1.6（ADR-019）由 V35 追加 POSITION（DDL/约束原文不改）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.role_assignment (
    role_assignment_id VARCHAR(32) NOT NULL,
    tenant_id          VARCHAR(32) NOT NULL,
    role_id            VARCHAR(32) NOT NULL,
    carrier_type       VARCHAR(16) NOT NULL,
    carrier_id         VARCHAR(32) NOT NULL,
    record_status      VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    version_no         INT         NOT NULL DEFAULT 1,
    valid_from         TIMESTAMPTZ NOT NULL,
    valid_to           TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from   TIMESTAMPTZ NOT NULL DEFAULT now(),
    transaction_to     TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by         VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by         VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_role_assignment PRIMARY KEY (role_assignment_id, version_no),
    CONSTRAINT fk_ra_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_ra_role FOREIGN KEY (role_id) REFERENCES orgauth_authz.role (role_id),
    CONSTRAINT ck_ra_carrier_type CHECK (carrier_type IN ('ASSIGNMENT', 'ORG_MEMBERSHIP')),
    CONSTRAINT ck_ra_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_ra_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_ra_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_ra_version CHECK (version_no >= 1)
);

-- I05：权限策略展开
CREATE INDEX IF NOT EXISTS idx_role_assignment_carrier
    ON orgauth_authz.role_assignment (tenant_id, carrier_type, carrier_id);

CREATE UNIQUE INDEX IF NOT EXISTS uk_role_assignment_current
    ON orgauth_authz.role_assignment (tenant_id, role_id, carrier_type, carrier_id)
    WHERE transaction_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_role_assignment_as_of
    ON orgauth_authz.role_assignment (tenant_id, valid_from, valid_to);

COMMENT ON TABLE orgauth_authz.role_assignment IS '角色分配表（双时态）：角色授予给任职或虚拟成员载体；载体迁移须克隆重建（B3 §3.3），虚拟成员失效须级联失效';
COMMENT ON COLUMN orgauth_authz.role_assignment.role_assignment_id IS '分配ID（雪花ID转字符串，业务主键之一）';
COMMENT ON COLUMN orgauth_authz.role_assignment.tenant_id          IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.role_assignment.role_id            IS '角色ID，写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_assignment.carrier_type       IS '载体类型枚举：ASSIGNMENT-任职 / ORG_MEMBERSHIP-虚拟成员 / POSITION-岗位（v1.6 起，由 V35 追加；ADR-019），写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_assignment.carrier_id         IS '载体ID（assignment_id 或 membership_id），写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_assignment.record_status      IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_authz.role_assignment.version_no         IS '实体版本号（从 1 递增）';
COMMENT ON COLUMN orgauth_authz.role_assignment.valid_from         IS '授权生效时间（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_authz.role_assignment.valid_to           IS '授权失效时间（含时区，infinity 表示至今）；失效只闭合本列';
COMMENT ON COLUMN orgauth_authz.role_assignment.transaction_from   IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_authz.role_assignment.transaction_to     IS '系统记录时间止（含时区，infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_authz.role_assignment.created_by         IS '创建人ID';
COMMENT ON COLUMN orgauth_authz.role_assignment.created_at         IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_authz.role_assignment.updated_by         IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_authz.role_assignment.updated_at         IS '最后修改时间（含时区，仅排障用）';

-- -----------------------------------------------------------------------------
-- AUTHZ-08 · authz_decision_log 鉴权决策日志表（只追加，按月 RANGE 分区）
--   分区键 = created_at（审计时间轴，NOT NULL DEFAULT now()，分区键不能为空）；
--   分区表主键必须包含分区键 → PK(log_id, created_at)
--   留存策略（D-5 建议）：DENY 全留 180 天 / ALLOW 10% 采样 30 天 / 冷分区 DROP
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_decision_log (
    log_id          VARCHAR(32) NOT NULL,
    tenant_id       VARCHAR(32) NOT NULL,
    party_id        VARCHAR(32) NULL,
    request_payload JSONB       NOT NULL,
    decision        VARCHAR(8)  NOT NULL,
    latency_ms      INT         NOT NULL DEFAULT 0,
    policy_version  BIGINT      NOT NULL DEFAULT 1,
    trace_id        VARCHAR(64) NULL,
    created_by      VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by      VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_authz_decision_log PRIMARY KEY (log_id, created_at),
    CONSTRAINT ck_adl_decision CHECK (decision IN ('ALLOW', 'DENY')),
    CONSTRAINT ck_adl_latency CHECK (latency_ms >= 0),
    CONSTRAINT ck_adl_policy_version CHECK (policy_version >= 1),
    CONSTRAINT ck_adl_payload_object CHECK (jsonb_typeof(request_payload) = 'object')
) PARTITION BY RANGE (created_at);

-- 月度分区（东八区自然月；用带偏移量的字面量，避免依赖会话 TimeZone）
-- 用 DO 块判存在后再建，确保重复执行不因“分区已存在/默认分区重叠”报错
DO $do$
BEGIN
    IF to_regclass('orgauth_authz.authz_decision_log_p202611') IS NULL THEN
        EXECUTE $sql$CREATE TABLE orgauth_authz.authz_decision_log_p202611
            PARTITION OF orgauth_authz.authz_decision_log
            FOR VALUES FROM ('2026-11-01 00:00:00+08') TO ('2026-12-01 00:00:00+08')$sql$;
    END IF;
    IF to_regclass('orgauth_authz.authz_decision_log_p202612') IS NULL THEN
        EXECUTE $sql$CREATE TABLE orgauth_authz.authz_decision_log_p202612
            PARTITION OF orgauth_authz.authz_decision_log
            FOR VALUES FROM ('2026-12-01 00:00:00+08') TO ('2027-01-01 00:00:00+08')$sql$;
    END IF;
    IF to_regclass('orgauth_authz.authz_decision_log_p202701') IS NULL THEN
        EXECUTE $sql$CREATE TABLE orgauth_authz.authz_decision_log_p202701
            PARTITION OF orgauth_authz.authz_decision_log
            FOR VALUES FROM ('2027-01-01 00:00:00+08') TO ('2027-02-01 00:00:00+08')$sql$;
    END IF;
    -- 兜底分区：分区维护 Job 未及时建月分区时不至于写入失败（运维应定期把数据搬到正式月分区）
    IF to_regclass('orgauth_authz.authz_decision_log_default') IS NULL THEN
        EXECUTE 'CREATE TABLE orgauth_authz.authz_decision_log_default
            PARTITION OF orgauth_authz.authz_decision_log DEFAULT';
    END IF;
END
$do$;

-- I14：排障查询（tenant_id, created_at DESC）
CREATE INDEX IF NOT EXISTS idx_adl_tenant_time
    ON orgauth_authz.authz_decision_log (tenant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_adl_decision_time
    ON orgauth_authz.authz_decision_log (tenant_id, decision, created_at DESC);

COMMENT ON TABLE orgauth_authz.authz_decision_log IS '鉴权决策日志表：只追加，按 created_at 月分区，冷分区直接 DROP；记录 policy_version 以支持判定复现（B8）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.log_id          IS '日志ID（雪花ID转字符串，主键之一）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.tenant_id       IS '租户ID（多租户隔离字段，分区裁剪后仍走本列过滤）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.party_id        IS '请求主体人员ID（服务账号调用时可为空）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.request_payload IS '鉴权请求原文 JSONB（principal/action/resource/context，含 as_of、as_known_at）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.decision        IS '判定结果枚举：ALLOW-通过 / DENY-拒绝（Fail-closed 一律 DENY）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.latency_ms      IS '判定耗时（毫秒），用于 /check 50ms SLA 监控';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.policy_version  IS '判定时的策略版本号（tenant.policy_version 快照），用于缓存失效与降级对账（B8）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.trace_id        IS '全链路追踪ID，用于与业务侧日志串联';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.created_by      IS '创建人ID（写入者服务名）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.created_at      IS '判定时间（含时区，分区键，NOT NULL DEFAULT now()；同时是审计时间轴）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.updated_by      IS '最后修改人ID（本表只追加，正常恒等于 created_by）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.updated_at      IS '最后修改时间（本表只追加，正常恒等于 created_at）';

COMMENT ON TABLE orgauth_authz.authz_decision_log_p202611 IS '鉴权决策日志 2026-11 月分区';
COMMENT ON TABLE orgauth_authz.authz_decision_log_p202612 IS '鉴权决策日志 2026-12 月分区';
COMMENT ON TABLE orgauth_authz.authz_decision_log_p202701 IS '鉴权决策日志 2027-01 月分区';
COMMENT ON TABLE orgauth_authz.authz_decision_log_default IS '鉴权决策日志兜底分区：未建月分区时的落点，运维须定期迁移到正式月分区';
