-- =============================================================================
-- OrgAuth· orgauth_org · V3
-- 依据：冻结包 §2 通用字段 / §3.1 时态表 / §3.2 非时态表 / §3.3 新增表（N16/N17）
--       §4 枚举 / §5 U01,U02,U07,U11,U12 / §6 X03 / §7 I01,I03,I04,I10,I12,I13,I15
-- 时态表：org_unit / position / org_hierarchy（PK = 业务ID + version_no，只追加）
-- 幂等：CREATE TABLE / INDEX IF NOT EXISTS
-- =============================================================================

SET search_path = orgauth_org, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ORG-01 · org_view_definition 架构视图定义表（非时态）
--   ADMIN-行政 / FUNCTIONAL-管理 / VIRTUAL-虚拟，三张图动态配置
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_view_definition (
    view_id                        VARCHAR(32)  NOT NULL,
    tenant_id                      VARCHAR(32)  NOT NULL,
    view_code                      VARCHAR(64)  NOT NULL,
    view_name                      VARCHAR(200) NOT NULL,
    allowed_org_natures            JSONB        NOT NULL DEFAULT '["EMPLOYMENT"]'::jsonb,
    membership_carrier             VARCHAR(16)  NOT NULL DEFAULT 'ASSIGNMENT',
    participates_in_legal_reporting BOOLEAN     NOT NULL DEFAULT FALSE,
    is_active                      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by                     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at                     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by                     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at                     TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_view_definition PRIMARY KEY (view_id),
    CONSTRAINT fk_ovd_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT uk_org_view_definition UNIQUE (tenant_id, view_code),          -- U07
    CONSTRAINT ck_ovd_membership_carrier CHECK (membership_carrier IN ('ASSIGNMENT', 'ORG_MEMBERSHIP', 'BOTH')),
    CONSTRAINT ck_ovd_allowed_natures_array CHECK (jsonb_typeof(allowed_org_natures) = 'array'),
    CONSTRAINT ck_ovd_allowed_natures_values
        CHECK (allowed_org_natures <@ '["EMPLOYMENT", "VIRTUAL", "HYBRID"]'::jsonb),
    CONSTRAINT ck_ovd_view_code_not_blank CHECK (btrim(view_code) <> '')
);

COMMENT ON TABLE orgauth_org.org_view_definition IS '架构视图定义表：行政/管理/虚拟三张图的元数据，非时态；allowed_org_natures 是视图合法性校验（硬约束 7）的唯一依据';
COMMENT ON COLUMN orgauth_org.org_view_definition.view_id                         IS '视图ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_org.org_view_definition.tenant_id                       IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_org.org_view_definition.view_code                       IS '视图编码（ADMIN/FUNCTIONAL/VIRTUAL），租户内唯一且不可修改（U07）';
COMMENT ON COLUMN orgauth_org.org_view_definition.view_name                       IS '视图名称（中文显示名），可修改';
COMMENT ON COLUMN orgauth_org.org_view_definition.allowed_org_natures             IS '允许挂载的组织性质 JSON 数组：["EMPLOYMENT"] / ["VIRTUAL","HYBRID"]，服务端写入前强校验（C08）';
COMMENT ON COLUMN orgauth_org.org_view_definition.membership_carrier              IS '成员载体枚举：ASSIGNMENT-任职 / ORG_MEMBERSHIP-虚拟成员 / BOTH-两者皆可';
COMMENT ON COLUMN orgauth_org.org_view_definition.participates_in_legal_reporting IS '是否参与法人合并报表：TRUE 时该视图的组织须能追溯到法人主体';
COMMENT ON COLUMN orgauth_org.org_view_definition.is_active                       IS '是否启用：停用用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_org.org_view_definition.created_by                      IS '创建人ID';
COMMENT ON COLUMN orgauth_org.org_view_definition.created_at                      IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_view_definition.updated_by                      IS '最后修改人ID';
COMMENT ON COLUMN orgauth_org.org_view_definition.updated_at                      IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- ORG-02 · org_unit 组织节点表（时态）
--   业务可变：org_name / ext；系统可写：record_status / lifecycle_status / legal_entity_id / org_nature
--   永不可变：org_unit_id / org_code / tenant_id / valid_from / transaction_from
--   虚拟域节点 legal_entity_id 必须为空（硬约束 2）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_unit (
    org_unit_id      VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    org_code         VARCHAR(64)  NOT NULL,
    org_name         VARCHAR(200) NOT NULL,
    org_nature       VARCHAR(16)  NOT NULL DEFAULT 'EMPLOYMENT',
    legal_entity_id  VARCHAR(32)  NULL,
    lifecycle_status VARCHAR(16)  NOT NULL DEFAULT 'NORMAL',
    ext              JSONB        NOT NULL DEFAULT '{}'::jsonb,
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

    CONSTRAINT pk_org_unit PRIMARY KEY (org_unit_id, version_no),
    CONSTRAINT fk_org_unit_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_org_unit_legal_entity FOREIGN KEY (legal_entity_id) REFERENCES orgauth_core.legal_entity (legal_entity_id),
    CONSTRAINT ck_org_unit_nature CHECK (org_nature IN ('EMPLOYMENT', 'VIRTUAL', 'HYBRID')),
    CONSTRAINT ck_org_unit_lifecycle CHECK (lifecycle_status IN ('NORMAL', 'FROZEN', 'DISSOLVED')),
    CONSTRAINT ck_org_unit_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_org_unit_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_org_unit_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_org_unit_version CHECK (version_no >= 1),
    CONSTRAINT ck_org_unit_code_not_blank CHECK (btrim(org_code) <> ''),
    CONSTRAINT ck_org_unit_name_not_blank CHECK (btrim(org_name) <> ''),
    CONSTRAINT ck_org_unit_ext_object CHECK (jsonb_typeof(ext) = 'object'),
    -- 虚拟域隔离：VIRTUAL 节点不得挂发薪法人（硬约束 2）
    CONSTRAINT ck_org_unit_virtual_no_legal CHECK (org_nature <> 'VIRTUAL' OR legal_entity_id IS NULL)
);

-- U01：组织编码全局唯一、永不复用（含已撤销）；仅对“当前认知行”生效，
--      历史版本行共用同一编码，靠 transaction_to 区分（见 README“U01/U02 强制规则”）
CREATE UNIQUE INDEX IF NOT EXISTS uk_org_unit_code
    ON orgauth_org.org_unit (tenant_id, org_code)
    WHERE transaction_to = 'infinity'::timestamptz;

-- I01：as_of 扫节点
CREATE INDEX IF NOT EXISTS idx_org_unit_as_of
    ON orgauth_org.org_unit (tenant_id, valid_from, valid_to);

-- I15：按成本中心/自定义字段检索
CREATE INDEX IF NOT EXISTS idx_org_unit_ext_gin
    ON orgauth_org.org_unit USING gin (ext jsonb_path_ops);

-- 当前态热行（/check 与树渲染起点）
CREATE INDEX IF NOT EXISTS idx_org_unit_current
    ON orgauth_org.org_unit (tenant_id, org_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;

COMMENT ON TABLE orgauth_org.org_unit IS '组织节点表（双时态）：实体域/虚拟域/混合域节点；只追加不覆盖，变更=闭合旧行+追加新行';
COMMENT ON COLUMN orgauth_org.org_unit.org_unit_id      IS '组织节点ID（雪花ID转字符串，业务主键之一，写入即锁定不可修改）';
COMMENT ON COLUMN orgauth_org.org_unit.tenant_id        IS '租户ID（多租户隔离字段，写入即锁定）';
COMMENT ON COLUMN orgauth_org.org_unit.org_code         IS '组织编码（租户内唯一、永不复用，含已撤销节点，U01），写入即锁定';
COMMENT ON COLUMN orgauth_org.org_unit.org_name         IS '组织名称（业务可变列，改名需产生新版本行）';
COMMENT ON COLUMN orgauth_org.org_unit.org_nature       IS '组织性质枚举：EMPLOYMENT-实体域 / VIRTUAL-虚拟域 / HYBRID-混合；仅系统可写，变更须走变更工单（N11）';
COMMENT ON COLUMN orgauth_org.org_unit.legal_entity_id  IS '发薪法人主体ID（虚拟域必须为空）；仅系统经变更工单可写';
COMMENT ON COLUMN orgauth_org.org_unit.lifecycle_status IS '业务状态枚举：NORMAL-正常 / FROZEN-冻结（处理纠纷）/ DISSOLVED-撤销；仅系统经变更工单可写';
COMMENT ON COLUMN orgauth_org.org_unit.ext              IS '自定义字段 JSONB（与主记录同周期写入，硬约束 6）';
COMMENT ON COLUMN orgauth_org.org_unit.record_status    IS '时态状态枚举：PLANNED-计划态 / ACTIVE-活跃态 / SUPERSEDED-已被替换；仅状态翻转 Job 与变更执行器可写';
COMMENT ON COLUMN orgauth_org.org_unit.version_no       IS '实体版本号（从 1 递增），对外事件 entity_version 与 SDK 缓存键使用本列';
COMMENT ON COLUMN orgauth_org.org_unit.valid_from       IS '业务有效时间起（含时区，闭区间起点，闭开区间 [valid_from, valid_to)）';
COMMENT ON COLUMN orgauth_org.org_unit.valid_to         IS '业务有效时间止（含时区，开区间终点；infinity 表示至今）';
COMMENT ON COLUMN orgauth_org.org_unit.transaction_from IS '系统记录时间起（含时区，默认为写入时刻）';
COMMENT ON COLUMN orgauth_org.org_unit.transaction_to   IS '系统记录时间止（含时区，infinity 表示当前认知行；闭合由系统写，业务禁写）';
COMMENT ON COLUMN orgauth_org.org_unit.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_org.org_unit.created_at       IS '创建时间（含时区，仅排障用）';
COMMENT ON COLUMN orgauth_org.org_unit.updated_by       IS '最后修改人ID（时态表中无业务含义，仅排障用）';
COMMENT ON COLUMN orgauth_org.org_unit.updated_at       IS '最后修改时间（含时区，时态表中无业务含义，仅排障用）';

-- -----------------------------------------------------------------------------
-- ORG-03 · position 岗位表（时态，D-3 决议：做时态，改名要留历史）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.position (
    position_id      VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    org_unit_id      VARCHAR(32)  NOT NULL,
    position_code    VARCHAR(64)  NOT NULL,
    position_name    VARCHAR(200) NOT NULL,
    job_family       VARCHAR(64)  NULL,
    is_active        BOOLEAN      NOT NULL DEFAULT TRUE,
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

    CONSTRAINT pk_position PRIMARY KEY (position_id, version_no),
    CONSTRAINT fk_position_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_position_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_position_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_position_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_position_version CHECK (version_no >= 1),
    CONSTRAINT ck_position_code_not_blank CHECK (btrim(position_code) <> ''),
    CONSTRAINT ck_position_name_not_blank CHECK (btrim(position_name) <> '')
);

-- U02：岗位编码租户内唯一、永不复用（当前认知行唯一）
CREATE UNIQUE INDEX IF NOT EXISTS uk_position_code
    ON orgauth_org.position (tenant_id, position_code)
    WHERE transaction_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_position_org_unit
    ON orgauth_org.position (tenant_id, org_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;

CREATE INDEX IF NOT EXISTS idx_position_as_of
    ON orgauth_org.position (tenant_id, valid_from, valid_to);

COMMENT ON TABLE orgauth_org.position IS '岗位表（双时态）：挂在实体组织下的岗位，改名/改序列产生新版本；U02 岗位编码租户内唯一';
COMMENT ON COLUMN orgauth_org.position.position_id      IS '岗位ID（雪花ID转字符串，业务主键之一，写入即锁定）';
COMMENT ON COLUMN orgauth_org.position.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_org.position.org_unit_id      IS '所属组织节点ID（写入即锁定，调整归属须走变更工单）';
COMMENT ON COLUMN orgauth_org.position.position_code    IS '岗位编码（租户内唯一、永不复用，U02），写入即锁定';
COMMENT ON COLUMN orgauth_org.position.position_name    IS '岗位名称（业务可变列，改名产生新版本）';
COMMENT ON COLUMN orgauth_org.position.job_family       IS '岗位序列/族（如管理序列、技术序列），业务可变';
COMMENT ON COLUMN orgauth_org.position.is_active        IS '是否启用：停用用 FALSE，业务可变';
COMMENT ON COLUMN orgauth_org.position.record_status    IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_org.position.version_no       IS '实体版本号（从 1 递增）';
COMMENT ON COLUMN orgauth_org.position.valid_from       IS '业务有效时间起（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_org.position.valid_to         IS '业务有效时间止（含时区，infinity 表示至今）';
COMMENT ON COLUMN orgauth_org.position.transaction_from IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_org.position.transaction_to   IS '系统记录时间止（含时区，infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_org.position.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_org.position.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_org.position.updated_by       IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_org.position.updated_at       IS '最后修改时间（含时区，仅排障用）';

-- -----------------------------------------------------------------------------
-- ORG-04 · org_hierarchy 组织层级关系表（时态，关系无属性）
--   path 为 ltree 物化路径（如 OU-A.OU-B.OU-C）；历史行 path 不可变，新行写新 path
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_hierarchy (
    hierarchy_id     VARCHAR(32) NOT NULL,
    tenant_id        VARCHAR(32) NOT NULL,
    view_id          VARCHAR(32) NOT NULL,
    parent_id        VARCHAR(32) NULL,
    child_id         VARCHAR(32) NOT NULL,
    path             ltree       NOT NULL,
    depth            INT         NOT NULL DEFAULT 1,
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

    CONSTRAINT pk_org_hierarchy PRIMARY KEY (hierarchy_id, version_no),
    CONSTRAINT fk_org_hierarchy_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_org_hierarchy_view FOREIGN KEY (view_id) REFERENCES orgauth_org.org_view_definition (view_id),
    CONSTRAINT ck_org_hierarchy_record_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_org_hierarchy_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_org_hierarchy_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_org_hierarchy_version CHECK (version_no >= 1),
    CONSTRAINT ck_org_hierarchy_depth CHECK (depth >= 1),
    CONSTRAINT ck_org_hierarchy_no_self CHECK (parent_id IS NULL OR parent_id <> child_id)
);

-- I03：子树展开 path <@ 'OU-A'
CREATE INDEX IF NOT EXISTS idx_org_hierarchy_path
    ON orgauth_org.org_hierarchy USING gist (path);

-- I04：直接子节点渲染
CREATE INDEX IF NOT EXISTS idx_org_hierarchy_parent
    ON orgauth_org.org_hierarchy (tenant_id, view_id, parent_id);

-- I10：as_known_at 历史树重建
CREATE INDEX IF NOT EXISTS idx_org_hierarchy_tx_range
    ON orgauth_org.org_hierarchy USING gist (tenant_id, tstzrange(valid_from, valid_to));

-- 同一视图下，一个子节点在“当前认知”里只能有一条有效父子关系
CREATE UNIQUE INDEX IF NOT EXISTS uk_org_hierarchy_current
    ON orgauth_org.org_hierarchy (tenant_id, view_id, child_id)
    WHERE transaction_to = 'infinity'::timestamptz;

COMMENT ON TABLE orgauth_org.org_hierarchy IS '组织层级关系表（双时态）：多视图树结构，path 为 ltree 物化路径；移动节点须同事务递归重写子孙 path';
COMMENT ON COLUMN orgauth_org.org_hierarchy.hierarchy_id     IS '层级关系ID（雪花ID转字符串，业务主键之一，写入即锁定）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.view_id          IS '所属架构视图ID，写入即锁定（同一对父子可存在于多张视图）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.parent_id        IS '父节点ID（根节点为 NULL）；仅系统经变更工单可写';
COMMENT ON COLUMN orgauth_org.org_hierarchy.child_id         IS '子节点ID（组织节点），写入即锁定';
COMMENT ON COLUMN orgauth_org.org_hierarchy.path             IS 'ltree 物化路径（如 OU-A.OU-B.OU-C），仅系统可写；历史行路径不可变';
COMMENT ON COLUMN orgauth_org.org_hierarchy.depth            IS '层级深度（从 1 开始，等于 nlevel(path)）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.record_status    IS '时态状态枚举：PLANNED / ACTIVE / SUPERSEDED，仅系统可写';
COMMENT ON COLUMN orgauth_org.org_hierarchy.version_no       IS '实体版本号（从 1 递增）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.valid_from       IS '业务有效时间起（含时区，闭开区间起点）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.valid_to         IS '业务有效时间止（含时区，infinity 表示至今）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.transaction_from IS '系统记录时间起（含时区）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.transaction_to   IS '系统记录时间止（含时区，infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.created_by       IS '创建人ID';
COMMENT ON COLUMN orgauth_org.org_hierarchy.created_at       IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.updated_by       IS '最后修改人ID（仅排障用）';
COMMENT ON COLUMN orgauth_org.org_hierarchy.updated_at       IS '最后修改时间（含时区，仅排障用）';

-- -----------------------------------------------------------------------------
-- ORG-05 · org_change_event 变更事件表（非时态，状态机推进）
--   流程：DRAFT → PENDING → EXECUTING → EFFECTIVE / FAILED / REJECTED / CANCELLED / ROLLED_BACK
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_change_event (
    change_id           VARCHAR(32)  NOT NULL,
    tenant_id           VARCHAR(32)  NOT NULL,
    change_type         VARCHAR(32)  NOT NULL,
    target_scope        VARCHAR(16)  NOT NULL DEFAULT 'ORG',
    target_org_unit_id  VARCHAR(32)  NOT NULL,
    status              VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
    effect_date         DATE         NOT NULL,
    operator_id         VARCHAR(32)  NOT NULL,
    parent_change_id    VARCHAR(32)  NULL,
    approved_by         VARCHAR(32)  NULL,
    approved_at         TIMESTAMPTZ  NULL,
    executed_at         TIMESTAMPTZ  NULL,
    executed_by         VARCHAR(32)  NULL,
    reject_reason       VARCHAR(500) NULL,
    created_by          VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by          VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_change_event PRIMARY KEY (change_id),
    CONSTRAINT fk_oce_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_oce_parent FOREIGN KEY (parent_change_id) REFERENCES orgauth_org.org_change_event (change_id),
    CONSTRAINT ck_oce_change_type CHECK (change_type IN ('SPLIT', 'MERGE', 'DISSOLVE', 'LEVEL_CHANGE', 'MOVE', 'ROLLBACK')),
    CONSTRAINT ck_oce_target_scope CHECK (target_scope IN ('ORG', 'PERSONNEL', 'BOTH')),
    CONSTRAINT ck_oce_status CHECK (status IN ('DRAFT', 'PENDING', 'EXECUTING', 'EFFECTIVE', 'REJECTED', 'CANCELLED', 'FAILED', 'ROLLED_BACK')),
    CONSTRAINT ck_oce_rollback_parent CHECK (change_type <> 'ROLLBACK' OR parent_change_id IS NOT NULL),
    CONSTRAINT ck_oce_reject_reason CHECK (status <> 'REJECTED' OR reject_reason IS NOT NULL)
);

-- X03（N13 修正）：同一部门同时只能存在一个未完成变更；FAILED 仍占锁
CREATE UNIQUE INDEX IF NOT EXISTS idx_org_change_active
    ON orgauth_org.org_change_event (tenant_id, target_org_unit_id)
    WHERE status IN ('PENDING', 'EXECUTING', 'FAILED');

CREATE INDEX IF NOT EXISTS idx_oce_tenant_status
    ON orgauth_org.org_change_event (tenant_id, status, effect_date);

CREATE INDEX IF NOT EXISTS idx_oce_parent
    ON orgauth_org.org_change_event (parent_change_id)
    WHERE parent_change_id IS NOT NULL;

COMMENT ON TABLE orgauth_org.org_change_event IS '变更事件表：拆/合/撤/层级调整/搬迁/回滚的工单主表，状态机 DRAFT→PENDING→EXECUTING→EFFECTIVE，含 N16 补齐的 8 个字段';
COMMENT ON COLUMN orgauth_org.org_change_event.change_id          IS '变更事件ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_org.org_change_event.tenant_id          IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_org.org_change_event.change_type        IS '变更类型枚举：SPLIT-拆 / MERGE-合 / DISSOLVE-撤 / LEVEL_CHANGE-层级升降 / MOVE-搬迁 / ROLLBACK-回滚；写入即锁定';
COMMENT ON COLUMN orgauth_org.org_change_event.target_scope       IS '变更影响域枚举：ORG-仅组织 / PERSONNEL-仅人员 / BOTH-两者';
COMMENT ON COLUMN orgauth_org.org_change_event.target_org_unit_id IS '变更目标组织节点ID（互斥锁维度，X03 部分唯一索引）';
COMMENT ON COLUMN orgauth_org.org_change_event.status             IS '状态枚举：DRAFT/PENDING/EXECUTING/EFFECTIVE/REJECTED/CANCELLED/FAILED/ROLLED_BACK；仅状态机推进可写';
COMMENT ON COLUMN orgauth_org.org_change_event.effect_date        IS '业务生效日期（DATE，与双时间轴解耦），仅 DRAFT 可改';
COMMENT ON COLUMN orgauth_org.org_change_event.operator_id        IS '发起人ID，写入即锁定';
COMMENT ON COLUMN orgauth_org.org_change_event.parent_change_id   IS '回滚指向的原变更事件ID（change_type=ROLLBACK 时必填），写入即锁定';
COMMENT ON COLUMN orgauth_org.org_change_event.approved_by        IS '审批人ID（HR 确认/审批后写入）';
COMMENT ON COLUMN orgauth_org.org_change_event.approved_at        IS '审批时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_change_event.executed_at        IS '执行完成时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_change_event.executed_by        IS '执行人/执行器ID';
COMMENT ON COLUMN orgauth_org.org_change_event.reject_reason      IS '驳回原因（status=REJECTED 时必填）';
COMMENT ON COLUMN orgauth_org.org_change_event.created_by         IS '创建人ID';
COMMENT ON COLUMN orgauth_org.org_change_event.created_at         IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_change_event.updated_by         IS '最后修改人ID';
COMMENT ON COLUMN orgauth_org.org_change_event.updated_at         IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- ORG-06 · org_change_mapping 变更映射表（提交后冻结）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_change_mapping (
    mapping_id     VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(32)  NOT NULL,
    change_id      VARCHAR(32)  NOT NULL,
    entity_type    VARCHAR(32)  NOT NULL,
    source_id      VARCHAR(32)  NOT NULL,
    target_id      VARCHAR(32)  NOT NULL,
    transfer_ratio NUMERIC(7,4) NULL,
    created_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_change_mapping PRIMARY KEY (mapping_id),
    CONSTRAINT fk_ocm_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_ocm_change FOREIGN KEY (change_id) REFERENCES orgauth_org.org_change_event (change_id),
    CONSTRAINT ck_ocm_entity_type CHECK (entity_type IN ('ORG', 'ASSIGNMENT', 'POSITION', 'ROLE')),
    CONSTRAINT uk_org_change_mapping UNIQUE (change_id, entity_type, source_id, target_id),   -- U11
    CONSTRAINT ck_ocm_transfer_ratio CHECK (transfer_ratio IS NULL OR (transfer_ratio >= 0 AND transfer_ratio <= 1))
);

CREATE INDEX IF NOT EXISTS idx_ocm_change
    ON orgauth_org.org_change_mapping (change_id);

COMMENT ON TABLE orgauth_org.org_change_mapping IS '变更映射表：源→目标实体映射，提交后全列冻结（U11 防重复映射）';
COMMENT ON COLUMN orgauth_org.org_change_mapping.mapping_id     IS '映射ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_org.org_change_mapping.tenant_id      IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_org.org_change_mapping.change_id      IS '所属变更事件ID，写入即锁定';
COMMENT ON COLUMN orgauth_org.org_change_mapping.entity_type    IS '实体类型枚举：ORG / ASSIGNMENT / POSITION / ROLE（N16 补齐），写入即锁定';
COMMENT ON COLUMN orgauth_org.org_change_mapping.source_id      IS '源实体ID，写入即锁定';
COMMENT ON COLUMN orgauth_org.org_change_mapping.target_id      IS '目标实体ID，写入即锁定';
COMMENT ON COLUMN orgauth_org.org_change_mapping.transfer_ratio IS '迁移比例（0~1，仅 MERGE/SPLIT 分摊参考；人不按比例切，永不自动执行）';
COMMENT ON COLUMN orgauth_org.org_change_mapping.created_by     IS '创建人ID';
COMMENT ON COLUMN orgauth_org.org_change_mapping.created_at     IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_change_mapping.updated_by     IS '最后修改人ID';
COMMENT ON COLUMN orgauth_org.org_change_mapping.updated_at     IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- ORG-07 · org_change_impact_item 变更影响项表（N17，预览结果留证）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_change_impact_item (
    item_id        VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(32)  NOT NULL,
    change_id      VARCHAR(32)  NOT NULL,
    entity_type    VARCHAR(32)  NOT NULL,
    entity_id      VARCHAR(32)  NOT NULL,
    action         VARCHAR(32)  NOT NULL,
    selected       BOOLEAN      NOT NULL DEFAULT TRUE,
    blocking_level VARCHAR(16)  NOT NULL,
    reason         VARCHAR(500) NULL,
    after_state    JSONB        NULL,
    created_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_change_impact_item PRIMARY KEY (item_id),
    CONSTRAINT fk_ocii_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_ocii_change FOREIGN KEY (change_id) REFERENCES orgauth_org.org_change_event (change_id),
    CONSTRAINT ck_ocii_entity_type CHECK (entity_type IN ('ASSIGNMENT', 'REPORTING', 'ROLE', 'SCOPE_POLICY', 'POSITION')),
    CONSTRAINT ck_ocii_action CHECK (action IN ('MIGRATE', 'CLOSE', 'REBUILD', 'INVALIDATE', 'KEEP')),
    CONSTRAINT ck_ocii_blocking_level CHECK (blocking_level IN ('BLOCK', 'WARN', 'INFO')),
    CONSTRAINT ck_ocii_after_state_object CHECK (after_state IS NULL OR jsonb_typeof(after_state) = 'object')
);

-- I12：预览页加载
CREATE INDEX IF NOT EXISTS idx_ocii_change_level
    ON orgauth_org.org_change_impact_item (change_id, blocking_level);

CREATE INDEX IF NOT EXISTS idx_ocii_change_entity
    ON orgauth_org.org_change_impact_item (change_id, entity_type);

COMMENT ON TABLE orgauth_org.org_change_impact_item IS '变更影响项表（N17）：影响预览逐行留证（HR 勾选、阻断原因、变更后状态），仅 selected 在 PENDING 前可改';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.item_id        IS '影响项ID（雪花ID转字符串，主键）';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.tenant_id      IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.change_id      IS '所属变更事件ID';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.entity_type    IS '受影响实体类型枚举：ASSIGNMENT / REPORTING / ROLE / SCOPE_POLICY / POSITION';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.entity_id      IS '受影响实体ID';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.action         IS '建议动作枚举：MIGRATE-迁移 / CLOSE-闭合 / REBUILD-重建 / INVALIDATE-失效 / KEEP-保留';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.selected       IS 'HR 是否勾选（默认 TRUE），仅 PENDING 前可改';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.blocking_level IS '阻断级别枚举：BLOCK-阻断 / WARN-警告 / INFO-提示';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.reason         IS '列出原因（给 HR 看的人话，如“随 A 部门并入 B 部门”）';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.after_state    IS '变更后状态 JSONB（如 {"org_unit_id":"OU-B","position":"部门负责人"}）';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.created_by     IS '创建人ID';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.created_at     IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.updated_by     IS '最后修改人ID';
COMMENT ON COLUMN orgauth_org.org_change_impact_item.updated_at     IS '最后修改时间（含时区）';

-- -----------------------------------------------------------------------------
-- ORG-08 · org_change_lock 变更互斥锁辅助表（B3 §11-Q3，MERGE/SPLIT 多节点加锁）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_change_lock (
    org_unit_id VARCHAR(32) NOT NULL,
    tenant_id   VARCHAR(32) NOT NULL,
    change_id   VARCHAR(32) NOT NULL,
    locked_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_change_lock PRIMARY KEY (org_unit_id),
    CONSTRAINT fk_ocl_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_ocl_change FOREIGN KEY (change_id) REFERENCES orgauth_org.org_change_event (change_id)
);

-- I13：释放锁
CREATE INDEX IF NOT EXISTS idx_org_change_lock_change
    ON orgauth_org.org_change_lock (change_id);

COMMENT ON TABLE orgauth_org.org_change_lock IS '变更互斥锁表：对一次变更涉及的所有组织节点（源+全部目标）加锁，释放于 EFFECTIVE/REJECTED/ROLLED_BACK';
COMMENT ON COLUMN orgauth_org.org_change_lock.org_unit_id IS '被锁组织节点ID（主键，一个节点同时只能被一个变更锁住）';
COMMENT ON COLUMN orgauth_org.org_change_lock.tenant_id   IS '租户ID（多租户隔离字段，N17 表结构补齐）';
COMMENT ON COLUMN orgauth_org.org_change_lock.change_id   IS '持有锁的变更事件ID';
COMMENT ON COLUMN orgauth_org.org_change_lock.locked_at   IS '加锁时间（含时区）';

-- -----------------------------------------------------------------------------
-- ORG-09 · org_structure_version 结构快照表（只存结构，不存任职）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_structure_version (
    version_id  VARCHAR(32) NOT NULL,
    tenant_id   VARCHAR(32) NOT NULL,
    change_id   VARCHAR(32) NOT NULL,
    snapshot_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    snapshot    JSONB       NOT NULL,
    node_count  INT         NOT NULL DEFAULT 0,
    created_by  VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by  VARCHAR(32) NOT NULL DEFAULT 'SYSTEM',
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_structure_version PRIMARY KEY (version_id),
    CONSTRAINT fk_osv_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_osv_change FOREIGN KEY (change_id) REFERENCES orgauth_org.org_change_event (change_id),
    CONSTRAINT uk_org_structure_version UNIQUE (change_id),        -- U12
    CONSTRAINT ck_osv_snapshot_object CHECK (jsonb_typeof(snapshot) = 'object'),
    CONSTRAINT ck_osv_node_count CHECK (node_count >= 0)
);

COMMENT ON TABLE orgauth_org.org_structure_version IS '结构快照表：一次变更一个快照（U12），只存节点+路径+父子，不存任职/角色（B3 §9）';
COMMENT ON COLUMN orgauth_org.org_structure_version.version_id  IS '快照ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_org.org_structure_version.tenant_id   IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_org.org_structure_version.change_id   IS '所属变更事件ID（唯一，一次变更一个快照）';
COMMENT ON COLUMN orgauth_org.org_structure_version.snapshot_at IS '快照生成时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_structure_version.snapshot    IS '结构快照 JSONB：节点、ltree 路径、父子关系（不含任职）';
COMMENT ON COLUMN orgauth_org.org_structure_version.node_count  IS '快照包含的节点数（用于校验与压测估算）';
COMMENT ON COLUMN orgauth_org.org_structure_version.created_by  IS '创建人ID';
COMMENT ON COLUMN orgauth_org.org_structure_version.created_at  IS '创建时间（含时区）';
COMMENT ON COLUMN orgauth_org.org_structure_version.updated_by  IS '最后修改人ID';
COMMENT ON COLUMN orgauth_org.org_structure_version.updated_at  IS '最后修改时间（含时区）';
