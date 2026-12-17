-- =============================================================================
-- OrgAuth· orgauth_assign · V4
-- 依据：冻结包 §3.1 时态表 / §4 枚举 / §6 排他约束 X01,X02 / §7 I02,I06,I07,I08
--       B3 §3 迁移规则（assignment 只闭合不删除）
-- 时态表：assignment / org_membership / reporting_relationship
-- 幂等：CREATE TABLE / INDEX IF NOT EXISTS；排他约束作为表约束内联，随建表一次性生效
-- =============================================================================

SET search_path = orgauth_assign, orgauth_org, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ASSIGN-01 · assignment 实体任职表（时态）
--   X01 ex_primary_uniq：一人一主职（仅实体域 EMPLOYMENT）
--   D-6：is_primary 与 assignment_type 一致性 CHECK
--   迁移铁律（B3 §3.1）：不保留 assignment_id，旧段只 UPDATE valid_to 闭合
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_assign.assignment (
    assignment_id    VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    party_id         VARCHAR(32)  NOT NULL,
    org_unit_id      VARCHAR(32)  NOT NULL,
    position_id      VARCHAR(32)  NULL,
    org_nature       VARCHAR(16)  NOT NULL DEFAULT 'EMPLOYMENT',
    legal_entity_id  VARCHAR(32)  NULL,
    is_primary       BOOLEAN      NOT NULL DEFAULT FALSE,
    assignment_type  VARCHAR(16)  NOT NULL DEFAULT 'CONCURRENT',
    record_status    VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    version_no       INT          NOT NULL DEFAULT 1,
    valid_from       TIMESTAMPTZ  NOT NULL,
    valid_to         TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from TIMESTAMPTZ  NOT NULL DEFAULT now(),
    transaction_to   TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_assignment PRIMARY KEY (assignment_id, version_no),
    CONSTRAINT fk_assignment_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_assignment_party FOREIGN KEY (party_id) REFERENCES orgauth_core.party (party_id),
    CONSTRAINT fk_assignment_legal_entity FOREIGN KEY (legal_entity_id) REFERENCES orgauth_core.legal_entity (legal_entity_id),
    CONSTRAINT ck_assignment_org_nature CHECK (org_nature IN ('EMPLOYMENT', 'VIRTUAL', 'HYBRID')),
    CONSTRAINT ck_assignment_type CHECK (assignment_type IN ('PRIMARY', 'CONCURRENT', 'SECONDMENT')),
    CONSTRAINT ck_assignment_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_assignment_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_assignment_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_assignment_version CHECK (version_no >= 1),
    -- D-6：布尔与类型必须一致；SECONDMENT 视为非主职
    CONSTRAINT ck_assignment_primary_consistent CHECK (is_primary = (assignment_type = 'PRIMARY')),

    -- X01 主职唯一（冻结包 §6，哨兵值 'infinity'）
    CONSTRAINT ex_primary_uniq EXCLUDE USING gist (
        tenant_id WITH =,
        party_id  WITH =,
        tstzrange(valid_from, valid_to) WITH &&
    ) WHERE (is_primary = TRUE AND org_nature = 'EMPLOYMENT' AND transaction_to = 'infinity'::timestamptz)
);

-- I06：as_of 区间包含判定（/check 50ms 关键索引）
CREATE INDEX IF NOT EXISTS idx_assignment_tx_range
    ON orgauth_assign.assignment USING gist (tenant_id, tstzrange(valid_from, valid_to));

-- I07：取“某人当前主职”（/check 第一步）
CREATE INDEX IF NOT EXISTS idx_assignment_party_current
    ON orgauth_assign.assignment (tenant_id, party_id, is_primary)
    WHERE valid_to = 'infinity'::timestamptz;

-- I08：取“某部门当前在职人数”
CREATE INDEX IF NOT EXISTS idx_assignment_org_current
    ON orgauth_assign.assignment (tenant_id, org_unit_id)
    WHERE valid_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_assignment_tx_current
    ON orgauth_assign.assignment (tenant_id, transaction_to)
    WHERE transaction_to = 'infinity'::timestamptz;

COMMENT ON TABLE orgauth_assign.assignment IS '实体任职表（双时态）：人员与实体组织节点的劳动关系，一人多段任职；迁移必须新生成 assignment_id，旧段只闭合不删除（B3 §3.1）';
COMMENT ON COLUMN orgauth_assign.assignment.assignment_id    IS '任职ID（雪花ID转字符串，业务主键之一）；迁移不保留，必须新生成，写入即锁定';
COMMENT ON COLUMN orgauth_assign.assignment.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_assign.assignment.party_id         IS '人员主体ID，写入即锁定（关联 orgauth_core.party）';
COMMENT ON COLUMN orgauth_assign.assignment.org_unit_id      IS '所属组织节点ID，仅系统经变更工单可写';
COMMENT ON COLUMN orgauth_assign.assignment.position_id      IS '岗位ID（可空；迁移时目标无同编码岗位则置空并提示）';
COMMENT ON COLUMN orgauth_assign.assignment.org_nature       IS '组织性质冗余列（冗余自 org_unit，供排他约束 WHERE 使用）；仅 orgauth-assign 领域服务可写（N11 协议）';
COMMENT ON COLUMN orgauth_assign.assignment.legal_entity_id  IS '发薪法人主体ID：非空时覆盖 org_unit.legal_entity_id；为空表示继承组织';
COMMENT ON COLUMN orgauth_assign.assignment.is_primary       IS '是否主职（与 assignment_type 强一致，D-6）';
COMMENT ON COLUMN orgauth_assign.assignment.assignment_type  IS '任职类型枚举：PRIMARY-主任职 / CONCURRENT-兼任 / SECONDMENT-借调（借调视为非主职）';
COMMENT ON COLUMN orgauth_assign.assignment.record_status    IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_assign.assignment.version_no       IS '实体版本号（从 1 递增），对外事件 entity_version 使用本列';
COMMENT ON COLUMN orgauth_assign.assignment.valid_from       IS '任职生效时间（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_assign.assignment.valid_to         IS '任职终止时间（含时区，infinity 表示至今）；离职/调岗只闭合本列';
COMMENT ON COLUMN orgauth_assign.assignment.transaction_from IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_assign.assignment.transaction_to   IS '系统记录时间止（含时区，infinity 表示当前认知行；闭合由系统写）';
COMMENT ON COLUMN orgauth_assign.assignment.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_assign.assignment.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_assign.assignment.updated_by       IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_assign.assignment.updated_at       IS '最后修改时间（含时区，仅排障用）';

-- -----------------------------------------------------------------------------
-- ASSIGN-02 · org_membership 虚拟组织成员表（时态）
--   org_unit_id 必须为 VIRTUAL/HYBRID 节点（由领域服务校验，硬约束 2）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_assign.org_membership (
    membership_id    VARCHAR(32) NOT NULL,
    tenant_id        VARCHAR(32) NOT NULL,
    party_id         VARCHAR(32) NOT NULL,
    org_unit_id      VARCHAR(32) NOT NULL,
    member_role      VARCHAR(16) NOT NULL DEFAULT 'MEMBER',
    record_status    VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    version_no       INT         NOT NULL DEFAULT 1,
    valid_from       TIMESTAMPTZ NOT NULL,
    valid_to         TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from TIMESTAMPTZ NOT NULL DEFAULT now(),
    transaction_to   TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by       VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by       VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_membership PRIMARY KEY (membership_id, version_no),
    CONSTRAINT fk_org_membership_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_org_membership_party FOREIGN KEY (party_id) REFERENCES orgauth_core.party (party_id),
    CONSTRAINT ck_org_membership_role CHECK (member_role IN ('CHAIR', 'MEMBER', 'SECRETARY')),
    CONSTRAINT ck_org_membership_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_org_membership_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_org_membership_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_org_membership_version CHECK (version_no >= 1)
);

CREATE INDEX IF NOT EXISTS idx_org_membership_party
    ON orgauth_assign.org_membership (tenant_id, party_id)
    WHERE transaction_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_org_membership_org
    ON orgauth_assign.org_membership (tenant_id, org_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;

COMMENT ON TABLE orgauth_assign.org_membership IS '虚拟组织成员表（双时态）：委员会/专项组成员；org_unit_id 必须是 VIRTUAL 或 HYBRID 节点（硬约束 2）';
COMMENT ON COLUMN orgauth_assign.org_membership.membership_id    IS '成员关系ID（雪花ID转字符串，业务主键之一），写入即锁定';
COMMENT ON COLUMN orgauth_assign.org_membership.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_assign.org_membership.party_id         IS '人员主体ID，写入即锁定';
COMMENT ON COLUMN orgauth_assign.org_membership.org_unit_id      IS '虚拟组织节点ID（必须为 VIRTUAL/HYBRID），写入即锁定';
COMMENT ON COLUMN orgauth_assign.org_membership.member_role      IS '成员角色枚举：CHAIR-主席 / MEMBER-委员 / SECRETARY-秘书（业务可变）';
COMMENT ON COLUMN orgauth_assign.org_membership.record_status    IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_assign.org_membership.version_no       IS '实体版本号（从 1 递增）';
COMMENT ON COLUMN orgauth_assign.org_membership.valid_from       IS '成员任期起（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_assign.org_membership.valid_to         IS '成员任期止（含时区，infinity 表示至今）；退出只闭合本列';
COMMENT ON COLUMN orgauth_assign.org_membership.transaction_from IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_assign.org_membership.transaction_to   IS '系统记录时间止（含时区，infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_assign.org_membership.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_assign.org_membership.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_assign.org_membership.updated_by       IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_assign.org_membership.updated_at       IS '最后修改时间（含时区，仅排障用）';

-- -----------------------------------------------------------------------------
-- ASSIGN-03 · reporting_relationship 汇报关系表（时态，任职→任职的连接）
--   X02 ex_solid_uniq：同一视图下同一任职只能有一条有效 SOLID 实线
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_assign.reporting_relationship (
    relationship_id   VARCHAR(32)  NOT NULL,
    tenant_id         VARCHAR(32)  NOT NULL,
    sub_assignment_id VARCHAR(32)  NOT NULL,
    sup_assignment_id VARCHAR(32)  NOT NULL,
    view_id           VARCHAR(32)  NOT NULL,
    relationship_type VARCHAR(24)  NOT NULL DEFAULT 'SOLID',
    discrepancy_reason VARCHAR(500) NULL,
    record_status     VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    version_no        INT          NOT NULL DEFAULT 1,
    valid_from        TIMESTAMPTZ  NOT NULL,
    valid_to          TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    transaction_to    TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_reporting_relationship PRIMARY KEY (relationship_id, version_no),
    CONSTRAINT fk_rr_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_rr_view FOREIGN KEY (view_id) REFERENCES orgauth_org.org_view_definition (view_id),
    CONSTRAINT ck_rr_type CHECK (relationship_type IN ('SOLID', 'DOTTED_FUNCTIONAL', 'MATRIX')),
    CONSTRAINT ck_rr_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_rr_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_rr_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_rr_version CHECK (version_no >= 1),
    CONSTRAINT ck_rr_no_self CHECK (sub_assignment_id <> sup_assignment_id),

    -- X02 SOLID 同视图唯一（冻结包 §6，哨兵值 'infinity'）
    CONSTRAINT ex_solid_uniq EXCLUDE USING gist (
        tenant_id WITH =,
        sub_assignment_id WITH =,
        view_id WITH =,
        tstzrange(valid_from, valid_to) WITH &&
    ) WHERE (relationship_type = 'SOLID' AND transaction_to = 'infinity'::timestamptz)
);

-- I02：汇报链递归
CREATE INDEX IF NOT EXISTS idx_rr_chain
    ON orgauth_assign.reporting_relationship (sub_assignment_id, relationship_type, valid_to);

CREATE INDEX IF NOT EXISTS idx_rr_sup
    ON orgauth_assign.reporting_relationship (tenant_id, sup_assignment_id)
    WHERE transaction_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_rr_tx_range
    ON orgauth_assign.reporting_relationship USING gist (tenant_id, tstzrange(valid_from, valid_to));

COMMENT ON TABLE orgauth_assign.reporting_relationship IS '汇报关系表（双时态）：任职→任职的连接，SOLID 实线受排他约束，DOTTED/MATRIX 需校验环路（硬约束 9）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.relationship_id    IS '汇报关系ID（雪花ID转字符串，业务主键之一），写入即锁定';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.tenant_id          IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.sub_assignment_id  IS '下级任职ID，写入即锁定';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.sup_assignment_id  IS '上级任职ID，写入即锁定（不得等于下级，防自环）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.view_id            IS '所属架构视图ID，写入即锁定（决定 SOLID 排他范围）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.relationship_type  IS '关系类型枚举：SOLID-实线行政 / DOTTED_FUNCTIONAL-虚线条线 / MATRIX-矩阵；改类型=新建关系';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.discrepancy_reason IS '与实际架构不一致的原因说明（如矩阵汇报的业务理由），业务可变';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.record_status      IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.version_no         IS '实体版本号（从 1 递增）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.valid_from         IS '汇报关系生效时间（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.valid_to           IS '汇报关系失效时间（含时区，infinity 表示至今）；只闭合本列';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.transaction_from   IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.transaction_to     IS '系统记录时间止（含时区，infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.created_by         IS '创建人ID';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.created_at         IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.updated_by         IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_assign.reporting_relationship.updated_at         IS '最后修改时间（含时区，仅排障用）';
