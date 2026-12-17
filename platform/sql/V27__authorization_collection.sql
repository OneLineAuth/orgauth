-- =============================================================================
-- V27 · 集合型授权对象（ADR-016，产品负责人 2026-11-16 裁决采纳；§11 含裁决）
--
-- 目的：授权对象可以是「跨组织、多对多、非树」的集合。板块 / 专业委员会 / 临时专班 /
--       区域协同小组都只是这**一个**机制的实例，一律不内置（ADR-016 §1、§3）。
--       集合是「范围来源」，不是新一层组织：它永不产生穿透（§11 R3）。
--
-- 本文件只做「只增不改」（新建 4 张表 + 改 2 张表）：
--   ① orgauth_authz.authz_collection                 集合定义（编码/名称/版本/成员数/启停）
--   ② orgauth_authz.authz_collection_member          显式成员（双时态、只追加）
--   ③ orgauth_authz.authz_collection_rule            规则来源（机制枚举二值、双时态、只追加）
--   ④ orgauth_authz.authz_collection_member_snapshot 成员快照（按 collection_version 不可变）
--   ⑤ orgauth_authz.scope_policy                      CHECK 扩一个机制值 COLLECTION（D10）
--   ⑥ orgauth_authz.authz_decision_log                补 3 列 + 1 个部分索引（R1）
--
-- 硬约束（ADR-016 D1 / §2 / §11，任何一条被放松即视为需求被改）：
--   · authz_collection **严禁** type / kind / category 列，**严禁**父集合字段（不嵌套）：
--     加一个分类列就是把客户语义写进 CHECK（ADR-014 R4），第三次评审必然加值、加判定分支；
--   · collection_code / collection_name 只是自由文本身份，**不得作为任何判定输入**（R2）；
--   · 规则类型只有两个「机制值」：ORG_VIEW_SUBTREE / ORG_VIEW_DEPTH；业务分类进应用线；
--   · 规则必须物化成版本快照，判定路径不求值、不递归组织树（D2 / TD-007）；
--   · 显式成员与规则**取并集**：同一 (collection, org_unit) 在快照里只有 1 行，
--     两者都命中时 source_kind='BOTH'（并集去重后仍标出来源，可回溯）。
--
-- 【跨 schema 边界 · ADR-013】
--   本文件不建任何跨 schema 物理外键（含 tenant / org_unit / isolation_unit）：
--   collection_id / org_unit_id / isolation_unit_id / rule_id/view_id 一律逻辑引用。
--   租户边界由 FORCE RLS + 写入侧保证，org 侧由快照与回填脚本对账，不做库内级联。
--
-- 幂等：IF NOT EXISTS / DROP POLICY IF EXISTS / DROP TRIGGER IF EXISTS / DO 块判约束；
--       重复执行不报错、不改既有数据（本文件不建任何集合实例，§7.1）。
-- 授权：orgauth_app 与 orgauth_migrator 各一份（TD-006：只测一个角色 = 没测）；
--       不授 DELETE / TRUNCATE；快照表对两个角色都只授 SELECT/INSERT（不可变）。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ① 集合定义：无 type、无业务字段、无父集合（D1，硬约束）
--    current_version=0 表示「建了但没物化」：判定侧一律 DENY COLLECTION_UNRESOLVED
--    （D9），因此这里再加一条 ck_ac_unmaterialized，禁止出现「0 版本却有成员数」。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_collection (
    collection_id   VARCHAR(32)  NOT NULL,
    tenant_id       VARCHAR(32)  NOT NULL,
    collection_code VARCHAR(64)  NOT NULL,
    collection_name VARCHAR(200) NOT NULL,
    current_version INT          NOT NULL DEFAULT 0,
    member_count    INT          NOT NULL DEFAULT 0,
    is_active       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_ac PRIMARY KEY (collection_id),
    CONSTRAINT uk_ac UNIQUE (tenant_id, collection_id),
    -- 租户内 code 唯一；code/name 都是自由文本，不做语义解释
    CONSTRAINT uk_ac_code UNIQUE (tenant_id, collection_code),
    CONSTRAINT ck_ac CHECK (btrim(collection_code) <> ''
                            AND btrim(collection_name) <> ''
                            AND current_version >= 0
                            AND member_count >= 0),
    -- 未物化（current_version=0）时成员数必须为 0，杜绝「建了但没物化」的窗口（§7.1）
    CONSTRAINT ck_ac_unmaterialized CHECK (current_version > 0 OR member_count = 0),
    -- §11 P2：成员硬上限 5 万，超限写入拒绝，绝不截断（截断 = 静默收窄）
    CONSTRAINT ck_ac_member_limit CHECK (member_count <= 50000)
);

-- 约束补齐（幂等；兼容「表已存在但约束缺失」的中间态）
DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'uk_ac'
                      AND conrelid = 'orgauth_authz.authz_collection'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection
            ADD CONSTRAINT uk_ac UNIQUE (tenant_id, collection_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'uk_ac_code'
                      AND conrelid = 'orgauth_authz.authz_collection'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection
            ADD CONSTRAINT uk_ac_code UNIQUE (tenant_id, collection_code);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ac'
                      AND conrelid = 'orgauth_authz.authz_collection'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection
            ADD CONSTRAINT ck_ac CHECK (btrim(collection_code) <> ''
                                        AND btrim(collection_name) <> ''
                                        AND current_version >= 0
                                        AND member_count >= 0);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ac_unmaterialized'
                      AND conrelid = 'orgauth_authz.authz_collection'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection
            ADD CONSTRAINT ck_ac_unmaterialized CHECK (current_version > 0 OR member_count = 0);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ac_member_limit'
                      AND conrelid = 'orgauth_authz.authz_collection'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection
            ADD CONSTRAINT ck_ac_member_limit CHECK (member_count <= 50000);
    END IF;
END
$do$;

-- 启停过滤（管理端列表）与编码检索
CREATE INDEX IF NOT EXISTS idx_ac_active
    ON orgauth_authz.authz_collection (tenant_id, is_active);

-- -----------------------------------------------------------------------------
-- ② 显式成员：双时态（业务时点 + 认知时点），只追加
--    变更 = 「闭合旧行（transaction_to=now()）+ 插入新行」，不物理删除（ADR-002 / D7）。
--    org_unit_id 是逻辑引用（不建跨 schema 物理外键），且不跟随组织版本号。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_collection_member (
    member_id        VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    collection_id    VARCHAR(32)  NOT NULL,
    org_unit_id      VARCHAR(32)  NOT NULL,
    version_no       INT          NOT NULL DEFAULT 1,
    record_status    VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    valid_from       TIMESTAMPTZ  NOT NULL,
    valid_to         TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from TIMESTAMPTZ  NOT NULL DEFAULT now(),
    transaction_to   TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_acm PRIMARY KEY (member_id, version_no),
    CONSTRAINT ck_acm_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_acm_tx CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_acm_version CHECK (version_no >= 1),
    CONSTRAINT ck_acm_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_acm_not_blank CHECK (btrim(collection_id) <> '' AND btrim(org_unit_id) <> '')
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acm_valid'
                      AND conrelid = 'orgauth_authz.authz_collection_member'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member
            ADD CONSTRAINT ck_acm_valid CHECK (valid_from < valid_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acm_tx'
                      AND conrelid = 'orgauth_authz.authz_collection_member'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member
            ADD CONSTRAINT ck_acm_tx CHECK (transaction_from < transaction_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acm_version'
                      AND conrelid = 'orgauth_authz.authz_collection_member'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member
            ADD CONSTRAINT ck_acm_version CHECK (version_no >= 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acm_status'
                      AND conrelid = 'orgauth_authz.authz_collection_member'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member
            ADD CONSTRAINT ck_acm_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acm_not_blank'
                      AND conrelid = 'orgauth_authz.authz_collection_member'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member
            ADD CONSTRAINT ck_acm_not_blank CHECK (btrim(collection_id) <> '' AND btrim(org_unit_id) <> '');
    END IF;
END
$do$;

-- 当前成员唯一：同一集合内同一组织节点只允许 1 行「当前认知」成员
-- （闭合旧行 + 插新行在同一事务内完成，中间态由事务隔离掩盖）
CREATE UNIQUE INDEX IF NOT EXISTS uk_acm_current
    ON orgauth_authz.authz_collection_member (tenant_id, collection_id, org_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;
-- 反查：某组织节点当前是哪些集合的成员（影响面 / 变更预览）
CREATE INDEX IF NOT EXISTS idx_acm_org
    ON orgauth_authz.authz_collection_member (tenant_id, org_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;

-- -----------------------------------------------------------------------------
-- ③ 规则来源：机制枚举只有两值（CHECK 不得出现任何业务分类值）
--    ORG_VIEW_SUBTREE = 以 org_unit_id 为根、在 view_id 视图下取整棵子树；
--    ORG_VIEW_DEPTH   = 同上但只取前 depth 层（depth 必填且 >=1）。
--    rule_value 是参数容器（JSONB object），内核不解释其语义，便于后续加参数而不改 DDL。
--    规则定义双时态、只追加：新规则版本 ⇒ 新行；物化时按版本整体切换（D7）。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_collection_rule (
    rule_id          VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    collection_id    VARCHAR(32)  NOT NULL,
    rule_type        VARCHAR(24)  NOT NULL,
    org_unit_id      VARCHAR(32)  NOT NULL,
    view_id          VARCHAR(32)  NOT NULL,
    depth            INT          NULL,
    rule_value       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    version_no       INT          NOT NULL DEFAULT 1,
    record_status    VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    valid_from       TIMESTAMPTZ  NOT NULL,
    valid_to         TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from TIMESTAMPTZ  NOT NULL DEFAULT now(),
    transaction_to   TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by       VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_acr PRIMARY KEY (rule_id, version_no),
    -- 机制值，只有两个；**严禁**追加业务分类（ADR-016 D1 / ADR-014 R4）
    CONSTRAINT ck_acr_type CHECK (rule_type IN ('ORG_VIEW_SUBTREE', 'ORG_VIEW_DEPTH')),
    -- depth 与规则类型严格绑定：DEPTH 必填且 >=1，SUBTREE 必须为空（不允许"隐式层级"）
    CONSTRAINT ck_acr_depth CHECK ((rule_type = 'ORG_VIEW_DEPTH') = (depth IS NOT NULL)
                                   AND (depth IS NULL OR depth >= 1)),
    CONSTRAINT ck_acr_view CHECK (btrim(view_id) <> ''),
    CONSTRAINT ck_acr_not_blank CHECK (btrim(collection_id) <> '' AND btrim(org_unit_id) <> ''),
    CONSTRAINT ck_acr_value_object CHECK (jsonb_typeof(rule_value) = 'object'),
    CONSTRAINT ck_acr_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_acr_tx CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_acr_version CHECK (version_no >= 1),
    CONSTRAINT ck_acr_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'))
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_depth'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_depth CHECK ((rule_type = 'ORG_VIEW_DEPTH') = (depth IS NOT NULL)
                                               AND (depth IS NULL OR depth >= 1));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_view'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_view CHECK (btrim(view_id) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_not_blank'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_not_blank CHECK (btrim(collection_id) <> '' AND btrim(org_unit_id) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_value_object'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_value_object CHECK (jsonb_typeof(rule_value) = 'object');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_valid'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_valid CHECK (valid_from < valid_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_tx'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_tx CHECK (transaction_from < transaction_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_version'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_version CHECK (version_no >= 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acr_status'
                      AND conrelid = 'orgauth_authz.authz_collection_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_rule
            ADD CONSTRAINT ck_acr_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'));
    END IF;
END
$do$;

-- 当前规则版本唯一：一条规则同时只有 1 行「当前认知」定义
CREATE UNIQUE INDEX IF NOT EXISTS uk_acr_current
    ON orgauth_authz.authz_collection_rule (tenant_id, rule_id)
    WHERE transaction_to = 'infinity'::timestamptz;
-- 物化时按集合取当前规则（消费者读路径）
CREATE INDEX IF NOT EXISTS idx_acr_collection
    ON orgauth_authz.authz_collection_rule (tenant_id, collection_id)
    WHERE transaction_to = 'infinity'::timestamptz;

-- -----------------------------------------------------------------------------
-- ④ 成员快照：判定唯一数据源（D2 / D8）
--    · 按 collection_version 不可变：同版本不重写，新成员 = 新版本（整体切换）；
--    · isolation_unit_id 物化冗余（来源于 authz_org_isolation_snapshot）：隔离过滤与
--      计数走 idx_acms_filter，一次索引条件而不是递归组织树；
--    · 无 transaction_to：快照是「版本的事实」，不参与认知时点闭合（D3）；
--    · (tenant, collection, version, org_unit) 唯一 ⇒ 显式成员与规则取并集、去重后每节点 1 行。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_collection_member_snapshot (
    tenant_id          VARCHAR(32) NOT NULL,
    collection_id      VARCHAR(32) NOT NULL,
    collection_version INT         NOT NULL,
    org_unit_id        VARCHAR(32) NOT NULL,
    source_kind        VARCHAR(16) NOT NULL,
    rule_id            VARCHAR(32) NULL,
    isolation_unit_id  VARCHAR(32) NOT NULL,
    valid_from         TIMESTAMPTZ NOT NULL,
    valid_to           TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    built_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    source_message_id  VARCHAR(32) NULL,

    -- 版本内每组织节点唯一（并集去重；ADR §4 草案 PK 含 source_kind，
    -- 本实现按任务口径收敛为 4 列，两个来源同时命中时记 source_kind='BOTH'）
    CONSTRAINT pk_acms PRIMARY KEY (tenant_id, collection_id, collection_version, org_unit_id),
    -- EXPLICIT = 显式成员；RULE = 由规则生成；BOTH = 两者都命中（并集去重后仍可回溯）
    CONSTRAINT ck_acms_source CHECK (source_kind IN ('EXPLICIT', 'RULE', 'BOTH')),
    -- RULE/BOTH 必须有 rule_id，EXPLICIT 不得有（可解释性：这条成员是谁生成的）
    CONSTRAINT ck_acms_rule CHECK ((source_kind = 'EXPLICIT') = (rule_id IS NULL)),
    CONSTRAINT ck_acms_version CHECK (collection_version >= 1),
    CONSTRAINT ck_acms_valid CHECK (valid_from < valid_to),
    -- 物化冗余列不得为空：空隔离单元会让过滤条件失效（fail-open 风险）
    CONSTRAINT ck_acms_isolation CHECK (btrim(isolation_unit_id) <> '')
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acms_source'
                      AND conrelid = 'orgauth_authz.authz_collection_member_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member_snapshot
            ADD CONSTRAINT ck_acms_source CHECK (source_kind IN ('EXPLICIT', 'RULE', 'BOTH'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acms_rule'
                      AND conrelid = 'orgauth_authz.authz_collection_member_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member_snapshot
            ADD CONSTRAINT ck_acms_rule CHECK ((source_kind = 'EXPLICIT') = (rule_id IS NULL));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acms_version'
                      AND conrelid = 'orgauth_authz.authz_collection_member_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member_snapshot
            ADD CONSTRAINT ck_acms_version CHECK (collection_version >= 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acms_valid'
                      AND conrelid = 'orgauth_authz.authz_collection_member_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member_snapshot
            ADD CONSTRAINT ck_acms_valid CHECK (valid_from < valid_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_acms_isolation'
                      AND conrelid = 'orgauth_authz.authz_collection_member_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_collection_member_snapshot
            ADD CONSTRAINT ck_acms_isolation CHECK (btrim(isolation_unit_id) <> '');
    END IF;
END
$do$;

-- 过滤与计数：判定路径只做 1–2 次索引计数，不取成员 id 列表（D8）
CREATE INDEX IF NOT EXISTS idx_acms_filter
    ON orgauth_authz.authz_collection_member_snapshot
       (tenant_id, collection_id, collection_version, isolation_unit_id);
-- 反查：某组织节点出现在哪些集合版本中（影响面 / 展开校验）
CREATE INDEX IF NOT EXISTS idx_acms_reverse
    ON orgauth_authz.authz_collection_member_snapshot (tenant_id, org_unit_id, collection_id);

-- ④b 版本不可变：DDL 层兜底（授权层已不授 UPDATE，超级用户也可能误改）
--    重物化 = 写新 collection_version，绝不就地改写旧版本（D3：回溯的对象是版本）。
CREATE OR REPLACE FUNCTION orgauth_authz.fn_acms_immutable()
RETURNS trigger
LANGUAGE plpgsql
AS $fn$
BEGIN
    RAISE EXCEPTION '集合成员快照不可变（ADR-016 D3）：集合 % 的版本 % 不得就地改写/删除，请生成新 collection_version',
        OLD.collection_id, OLD.collection_version
        USING ERRCODE = '23514',
              HINT = '新增/撤销成员请写新版本并整体切换 current_version；本表只接受 INSERT。';
END
$fn$;

REVOKE ALL ON FUNCTION orgauth_authz.fn_acms_immutable() FROM PUBLIC;

DROP TRIGGER IF EXISTS tg_acms_immutable ON orgauth_authz.authz_collection_member_snapshot;
CREATE TRIGGER tg_acms_immutable
    BEFORE UPDATE OR DELETE ON orgauth_authz.authz_collection_member_snapshot
    FOR EACH ROW
    EXECUTE FUNCTION orgauth_authz.fn_acms_immutable();

-- -----------------------------------------------------------------------------
-- ⑤ scope_policy：CHECK 扩一个「机制值」COLLECTION（D10）
--    rule_value 形如 {"collection_id":"COL-..."}；view_id 仍必填（D5：集合不自带维度）。
--    幂等且带等锁：仅当现有 CHECK 定义里还没有 COLLECTION 时才重建，避免每次重跑都拿锁。
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
DO $do$
DECLARE
    v_def text;
BEGIN
    SELECT pg_get_constraintdef(k.oid) INTO v_def
      FROM pg_constraint k
     WHERE k.conname = 'ck_scope_policy_rule_type'
       AND k.conrelid = 'orgauth_authz.scope_policy'::regclass;

    IF v_def IS NULL OR v_def NOT LIKE '%COLLECTION%' THEN
        ALTER TABLE orgauth_authz.scope_policy
            DROP CONSTRAINT IF EXISTS ck_scope_policy_rule_type;
        ALTER TABLE orgauth_authz.scope_policy
            ADD CONSTRAINT ck_scope_policy_rule_type
            CHECK (scope_rule_type IN ('SELF', 'ORG_TREE', 'CUSTOM_EXPRESSION', 'ALL', 'COLLECTION'));
    END IF;
END
$do$;
RESET lock_timeout;

-- -----------------------------------------------------------------------------
-- ⑥ 判定日志补 3 列（R1：过滤必须可解释；D3：记版本而非仅 id）
--    collection_id / collection_version：本次判定用到的集合版本
--    filtered_out_count：被隔离闸门过滤掉的成员数（「静默收窄」必须给数字，§11 R1）
--    注：authz_decision_log 是分区父表，ALTER TABLE ADD COLUMN 会自动下发到全部分区，
--        无需逐分区执行（PG 行为）。
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_decision_log
    ADD COLUMN IF NOT EXISTS collection_id      VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS collection_version INT         NULL,
    ADD COLUMN IF NOT EXISTS filtered_out_count INT         NULL;
RESET lock_timeout;

-- 按集合回溯判定（子集很小，用部分索引；分区父表上的索引会级联到各分区）
CREATE INDEX IF NOT EXISTS idx_adl_collection
    ON orgauth_authz.authz_decision_log (tenant_id, created_at DESC)
    WHERE collection_id IS NOT NULL;

-- -----------------------------------------------------------------------------
-- ⑦ RLS：四表逐一 ENABLE + FORCE，策略同时给 USING 与 WITH CHECK
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.authz_collection ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_collection FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_ac_tenant ON orgauth_authz.authz_collection;
CREATE POLICY p_ac_tenant ON orgauth_authz.authz_collection
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.authz_collection_member ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_collection_member FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_acm_tenant ON orgauth_authz.authz_collection_member;
CREATE POLICY p_acm_tenant ON orgauth_authz.authz_collection_member
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.authz_collection_rule ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_collection_rule FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_acr_tenant ON orgauth_authz.authz_collection_rule;
CREATE POLICY p_acr_tenant ON orgauth_authz.authz_collection_rule
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.authz_collection_member_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_collection_member_snapshot FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_acms_tenant ON orgauth_authz.authz_collection_member_snapshot;
CREATE POLICY p_acms_tenant ON orgauth_authz.authz_collection_member_snapshot
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- -----------------------------------------------------------------------------
-- ⑧ 授权：双角色各一份（TD-006）；不授 DELETE / TRUNCATE
--    快照表对 app 与 migrator 都只授 SELECT/INSERT：重物化由消费者写新版本完成，
--    没有任何角色可以就地改写历史版本（与 ④b 的触发器双保险）。
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_collection                 TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_collection                 TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_collection_member          TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_collection_member          TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_collection_rule            TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_collection_rule            TO orgauth_migrator;
GRANT SELECT, INSERT         ON orgauth_authz.authz_collection_member_snapshot TO orgauth_app;
GRANT SELECT, INSERT         ON orgauth_authz.authz_collection_member_snapshot TO orgauth_migrator;

-- 快照不可变（D3）的第二道闸：V7 的 ALTER DEFAULT PRIVILEGES 会给「此后新建」的
-- authz 表自动下发 SELECT/INSERT/UPDATE 给 orgauth_app —— 正是本表。不显式回收，
-- 「只授 SELECT/INSERT」会被默认权限静默覆盖（2026-11-16 实测：UPDATE 可用）。
REVOKE UPDATE, DELETE, TRUNCATE ON orgauth_authz.authz_collection_member_snapshot FROM orgauth_app;

-- 审计角色只读（角色由 V7 创建；单独重跑本文件时可能不存在，故判存在再授）
DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_audit') THEN
        GRANT SELECT ON orgauth_authz.authz_collection                 TO orgauth_audit;
        GRANT SELECT ON orgauth_authz.authz_collection_member          TO orgauth_audit;
        GRANT SELECT ON orgauth_authz.authz_collection_rule            TO orgauth_audit;
        GRANT SELECT ON orgauth_authz.authz_collection_member_snapshot TO orgauth_audit;
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- ⑨ 注释（只描述机制；不写入任何客户口径、不出现任何分类词）
-- -----------------------------------------------------------------------------
COMMENT ON TABLE orgauth_authz.authz_collection
    IS 'ADR-016 集合型授权对象：跨组织/多对多/非树的「范围来源」；无 type/kind/category、无父集合、不携带穿透';
COMMENT ON COLUMN orgauth_authz.authz_collection.collection_id
    IS '集合ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_authz.authz_collection.collection_code
    IS '集合编码（租户内唯一、不可空白）：自由文本身份，**不得作为任何判定输入**（ADR-016 §11 R2）';
COMMENT ON COLUMN orgauth_authz.authz_collection.collection_name
    IS '集合名称（不可空白）：自由文本，内核不解释，不参与判定（ADR-016 §11 R2）';
COMMENT ON COLUMN orgauth_authz.authz_collection.current_version
    IS '当前生效的成员快照版本；0 = 建了但未物化，判定侧一律 DENY COLLECTION_UNRESOLVED（ADR-016 D9）';
COMMENT ON COLUMN orgauth_authz.authz_collection.member_count
    IS '当前版本成员数（判定只取此计数，不取 id 列表，ADR-016 D8）；硬上限 5 万，超限写入拒绝';
COMMENT ON COLUMN orgauth_authz.authz_collection.is_active
    IS '是否启用；停用后判定返回 DENY COLLECTION_UNRESOLVED，不物理删除';

COMMENT ON TABLE orgauth_authz.authz_collection_member
    IS 'ADR-016 集合显式成员（双时态、只追加）：变更 = 闭合旧行 + 插新行，不物理删除';
COMMENT ON COLUMN orgauth_authz.authz_collection_member.collection_id
    IS '逻辑引用 → orgauth_authz.authz_collection.collection_id（同 schema 亦不做级联删除）';
COMMENT ON COLUMN orgauth_authz.authz_collection_member.org_unit_id
    IS '逻辑引用 → orgauth_org.org_unit.org_unit_id（跨 schema 不建物理外键；不跟随组织版本号）';
COMMENT ON COLUMN orgauth_authz.authz_collection_member.valid_from
    IS '业务时点起（ADR-002）；valid_to=infinity 表示至今';
COMMENT ON COLUMN orgauth_authz.authz_collection_member.transaction_to
    IS '认知时点止；infinity = 当前认知行（uk_acm_current 保证每集合每节点仅 1 行）';

COMMENT ON TABLE orgauth_authz.authz_collection_rule
    IS 'ADR-016 集合规则来源（机制枚举二值、双时态、只追加）：只吃 authz 已有快照，必须物化成版本';
COMMENT ON COLUMN orgauth_authz.authz_collection_rule.rule_type
    IS '机制枚举，只允许 ORG_VIEW_SUBTREE / ORG_VIEW_DEPTH；业务分类不得写入本列（ADR-014 R4）';
COMMENT ON COLUMN orgauth_authz.authz_collection_rule.org_unit_id
    IS '规则起点组织节点（逻辑引用 → orgauth_org.org_unit）；规则在该视图下展开';
COMMENT ON COLUMN orgauth_authz.authz_collection_rule.view_id
    IS '规则求值使用的组织视图（逻辑引用 → orgauth_org.org_view_definition；集合本身不带维度，D5）';
COMMENT ON COLUMN orgauth_authz.authz_collection_rule.depth
    IS '仅 ORG_VIEW_DEPTH 使用：取前 depth 层，>=1；ORG_VIEW_SUBTREE 必须为 NULL（ck_acr_depth）';
COMMENT ON COLUMN orgauth_authz.authz_collection_rule.rule_value
    IS '规则参数容器（JSONB object，内核不解释语义）：新增参数不必改 DDL';

COMMENT ON TABLE orgauth_authz.authz_collection_member_snapshot
    IS 'ADR-016 集合成员快照：判定唯一数据源；按 collection_version 不可变（触发器 + 只授 SELECT/INSERT）';
COMMENT ON COLUMN orgauth_authz.authz_collection_member_snapshot.collection_version
    IS '快照版本号；回溯 = 取 built_at <= as_known_at 的最大版本（D3/P6：不承诺用今天的规则重算历史）';
COMMENT ON COLUMN orgauth_authz.authz_collection_member_snapshot.source_kind
    IS 'EXPLICIT / RULE / BOTH（并集去重后仍标出来源，用于可解释与回溯）';
COMMENT ON COLUMN orgauth_authz.authz_collection_member_snapshot.rule_id
    IS '产生本行的规则版本（source_kind=RULE/BOTH 时必填，EXPLICIT 时必空）';
COMMENT ON COLUMN orgauth_authz.authz_collection_member_snapshot.isolation_unit_id
    IS '物化冗余的隔离单元（逻辑引用 → orgauth_org.isolation_unit）：过滤与计数走 idx_acms_filter，不递归组织树';
COMMENT ON COLUMN orgauth_authz.authz_collection_member_snapshot.source_message_id
    IS '产生本版本的 outbox message_id（COLLECTION_SNAPSHOT），用于对账/排障';

COMMENT ON FUNCTION orgauth_authz.fn_acms_immutable()
    IS 'ADR-016 D3：成员快照按版本不可变，UPDATE/DELETE 一律拒绝（重物化 = 新版本）';

COMMENT ON COLUMN orgauth_authz.scope_policy.scope_rule_type
    IS '范围规则类型枚举：SELF-本人 / ORG_TREE-组织子树 / CUSTOM_EXPRESSION-自定义表达式 / ALL-全部 / COLLECTION-集合（ADR-016 D10 机制值）；改类型=新建';
COMMENT ON COLUMN orgauth_authz.scope_policy.scope_rule_value
    IS '规则参数 JSONB（ORG_TREE: {"org_unit_id":"OU-A"}；COLLECTION: {"collection_id":"COL-..."}；CUSTOM_EXPRESSION: {"expr":"..."}）';

COMMENT ON COLUMN orgauth_authz.authz_decision_log.collection_id
    IS 'ADR-016：本次判定命中的集合ID（未命中为 NULL；不写成员 id 列表，D8）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.collection_version
    IS 'ADR-016：本次判定使用的集合版本（回溯的对象是版本，不是名字，D3）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.filtered_out_count
    IS 'ADR-016 R1：被隔离闸门过滤掉的成员数（「过滤而非整体拒绝」必须可解释，不可静默收窄）';
