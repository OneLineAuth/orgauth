-- =============================================================================
-- V25 · 隔离单元模型（ADR-015，产品负责人 2026-11-16 已采纳）
--
-- 目的：给「租户内多个非法人机构」一个真正的隔离位置。
--       tenant_id 是计费与 RLS 的单位；隔离单元（isolation_unit）才是可见范围的单位。
--
-- 本文件只做「只增不改」：
--   ① orgauth_org.isolation_unit             单元定义（树、不可移动/删除）
--   ② orgauth_org.org_isolation_membership   组织节点归属（双时态，恰好 1 个当前行）
--   ③ orgauth_authz.authz_org_isolation_snapshot  authz 判定快照（/check 唯一数据源）
--   ④ orgauth_authz.isolation_penetration_grant   穿透授权（显式、带理由与批准人）
--   ⑤ orgauth_authz.authz_decision_log 补 3 个可空列 + 1 个部分索引（catalog-only，带等锁）
--
-- 设计约束（ADR-015/§4、§11）：
--   · 层级只用于治理与展示，不产生任何授权效果；单元不可移动/不可删除（只 is_active=false）；
--   · 「恰好 1 个当前归属」三重机制：BEFORE INSERT 默认继承（触发器唯一写入路径）、
--     WHERE transaction_to='infinity' 部分唯一索引、DEFERRABLE 约束触发器提交时断言；
--   · 双角色授权：orgauth_app 与 orgauth_migrator 各一份（TD-006 教训：只测一个角色）；
--     只授 SELECT/INSERT/UPDATE，不授 DELETE/TRUNCATE（全平台禁止物理删除）；
--   · idempotent：IF NOT EXISTS / DROP POLICY IF EXISTS / DROP TRIGGER IF EXISTS / DO 块判约束。
--
-- 【跨 schema 边界 · ADR-013 R10】
--   authz 侧的两张表（③④）不建任何跨 schema 物理外键——包括 tenant 与 org 引用，
--   一律只做逻辑引用；isolation_unit_id / isolation_path / target_path 的权威来源是
--   orgauth_org.isolation_unit，由 outbox 事件与回填脚本对账，不在库内做级联。
--   authz → orgauth_org.isolation_unit / org_isolation_membership 的只读属 ADR-013 R10 例外，
--   仅限「穿透授权创建时校验方向」与「快照回填」，禁止出现在 /check 判定路径上。
--   本文件的回填 SQL 不属 authz 运行期代码。
-- =============================================================================

SET search_path = orgauth_org, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ① 单元定义：非时态、不可移动、不可删除（调整 = 新建 + 迁成员）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.isolation_unit (
    isolation_unit_id VARCHAR(32)  NOT NULL,
    tenant_id         VARCHAR(32)  NOT NULL,
    unit_code         VARCHAR(64)  NOT NULL,
    unit_name         VARCHAR(200) NOT NULL,
    parent_unit_id    VARCHAR(32)  NULL,
    path              ltree        NOT NULL,
    depth             INT          NOT NULL,
    is_root           BOOLEAN      NOT NULL DEFAULT FALSE,
    is_active         BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_isolation_unit PRIMARY KEY (isolation_unit_id),
    CONSTRAINT fk_iu_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    -- 父单元自引用：父必须同租户；parent_unit_id 为 NULL 即根（见 ck_iu）
    CONSTRAINT fk_iu_parent FOREIGN KEY (tenant_id, parent_unit_id)
        REFERENCES orgauth_org.isolation_unit (tenant_id, isolation_unit_id),
    CONSTRAINT uk_iu UNIQUE (tenant_id, isolation_unit_id),
    CONSTRAINT uk_iu_code UNIQUE (tenant_id, unit_code),
    -- 唯一 CHECK 同时表达三件事：根 ⇔ 无父；depth 必须等于 path 层级；编码不可空白
    CONSTRAINT ck_iu CHECK (is_root = (parent_unit_id IS NULL)
                            AND depth = nlevel(path)
                            AND btrim(unit_code) <> '')
);

-- 约束补齐（幂等；兼容「表已存在但约束缺失」的中间态）
DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'fk_iu_tenant'
                      AND conrelid = 'orgauth_org.isolation_unit'::regclass) THEN
        ALTER TABLE orgauth_org.isolation_unit
            ADD CONSTRAINT fk_iu_tenant
            FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'fk_iu_parent'
                      AND conrelid = 'orgauth_org.isolation_unit'::regclass) THEN
        ALTER TABLE orgauth_org.isolation_unit
            ADD CONSTRAINT fk_iu_parent
            FOREIGN KEY (tenant_id, parent_unit_id)
            REFERENCES orgauth_org.isolation_unit (tenant_id, isolation_unit_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'uk_iu'
                      AND conrelid = 'orgauth_org.isolation_unit'::regclass) THEN
        ALTER TABLE orgauth_org.isolation_unit
            ADD CONSTRAINT uk_iu UNIQUE (tenant_id, isolation_unit_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'uk_iu_code'
                      AND conrelid = 'orgauth_org.isolation_unit'::regclass) THEN
        ALTER TABLE orgauth_org.isolation_unit
            ADD CONSTRAINT uk_iu_code UNIQUE (tenant_id, unit_code);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_iu'
                      AND conrelid = 'orgauth_org.isolation_unit'::regclass) THEN
        ALTER TABLE orgauth_org.isolation_unit
            ADD CONSTRAINT ck_iu CHECK (is_root = (parent_unit_id IS NULL)
                                        AND depth = nlevel(path)
                                        AND btrim(unit_code) <> '');
    END IF;
END
$do$;

-- 同租户仅 1 个根单元（ROOT）：默认单根 = 行为与 v1.1 完全一致
CREATE UNIQUE INDEX IF NOT EXISTS uk_iu_one_root
    ON orgauth_org.isolation_unit (tenant_id)
    WHERE is_root;
-- 同租户内 path 全局唯一（快照里的 path 永不失效：单元不可移动）
CREATE UNIQUE INDEX IF NOT EXISTS uk_iu_path
    ON orgauth_org.isolation_unit (tenant_id, path);
-- 树渲染 / 父节点展开
CREATE INDEX IF NOT EXISTS idx_iu_parent
    ON orgauth_org.isolation_unit (tenant_id, parent_unit_id);

-- -----------------------------------------------------------------------------
-- ② 组织节点归属：双时态独立表，不改 org_unit（ADR-002 / ADR-015 D2）
--    org 侧外键为【逻辑外键】：org_unit 主键是 (org_unit_id, version_no)，
--    归属按 org_unit_id 维度闭合/新插，不跟随组织版本号。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_isolation_membership (
    membership_id     VARCHAR(32)  NOT NULL,
    tenant_id         VARCHAR(32)  NOT NULL,
    org_unit_id       VARCHAR(32)  NOT NULL,
    isolation_unit_id VARCHAR(32)  NOT NULL,
    version_no        INT          NOT NULL DEFAULT 1,
    record_status     VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    valid_from        TIMESTAMPTZ  NOT NULL,
    valid_to          TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    transaction_to    TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    created_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by        VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_oim PRIMARY KEY (membership_id, version_no),
    CONSTRAINT fk_oim_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_oim_unit FOREIGN KEY (tenant_id, isolation_unit_id)
        REFERENCES orgauth_org.isolation_unit (tenant_id, isolation_unit_id),
    CONSTRAINT ck_oim_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_oim_tx CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_oim_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'))
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'fk_oim_tenant'
                      AND conrelid = 'orgauth_org.org_isolation_membership'::regclass) THEN
        ALTER TABLE orgauth_org.org_isolation_membership
            ADD CONSTRAINT fk_oim_tenant
            FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'fk_oim_unit'
                      AND conrelid = 'orgauth_org.org_isolation_membership'::regclass) THEN
        ALTER TABLE orgauth_org.org_isolation_membership
            ADD CONSTRAINT fk_oim_unit
            FOREIGN KEY (tenant_id, isolation_unit_id)
            REFERENCES orgauth_org.isolation_unit (tenant_id, isolation_unit_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_oim_valid'
                      AND conrelid = 'orgauth_org.org_isolation_membership'::regclass) THEN
        ALTER TABLE orgauth_org.org_isolation_membership
            ADD CONSTRAINT ck_oim_valid CHECK (valid_from < valid_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_oim_tx'
                      AND conrelid = 'orgauth_org.org_isolation_membership'::regclass) THEN
        ALTER TABLE orgauth_org.org_isolation_membership
            ADD CONSTRAINT ck_oim_tx CHECK (transaction_from < transaction_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_oim_status'
                      AND conrelid = 'orgauth_org.org_isolation_membership'::regclass) THEN
        ALTER TABLE orgauth_org.org_isolation_membership
            ADD CONSTRAINT ck_oim_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'));
    END IF;
END
$do$;

-- 当前归属唯一：一个组织节点同时只能有 1 行 transaction_to='infinity' 的归属
CREATE UNIQUE INDEX IF NOT EXISTS uk_oim_current
    ON orgauth_org.org_isolation_membership (tenant_id, org_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;
-- 按单元反查成员（迁成员、单元停用影响面）
CREATE INDEX IF NOT EXISTS idx_oim_unit
    ON orgauth_org.org_isolation_membership (tenant_id, isolation_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;

-- -----------------------------------------------------------------------------
-- ②b 提交时断言「当前归属行数 = 1」
--     部分唯一索引只能保证「≤1」，「=1」必须靠 DEFERRABLE 约束触发器在 COMMIT 时验证；
--     这样「闭合旧行 + 插新行」在同一事务内中间态短暂为 0 行也不会误报。
--     RLS 注意：表是 FORCE ROW LEVEL SECURITY，表 owner 也受策略约束；而 DEFERRABLE
--     触发器在 COMMIT 时才执行，此时会话的 app.current_tenant 可能属于另一个租户。
--     故函数内先按 NEW.tenant_id 设置本地 GUC（SET LOCAL 语义，事务结束自动复位）。
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION orgauth_org.fn_oim_assert_single_current()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = orgauth_org, pg_temp
AS $fn$
DECLARE
    v_prev  text;
    v_count integer;
BEGIN
    v_prev := current_setting('app.current_tenant', true);
    IF v_prev IS DISTINCT FROM NEW.tenant_id THEN
        PERFORM set_config('app.current_tenant', NEW.tenant_id, true);
    END IF;

    SELECT count(*) INTO v_count
      FROM orgauth_org.org_isolation_membership m
     WHERE m.tenant_id = NEW.tenant_id
       AND m.org_unit_id = NEW.org_unit_id
       AND m.transaction_to = 'infinity'::timestamptz;

    -- 复位：仅在原本有租户上下文时还原（NULL 只可能出现在 BYPASSRLS 迁移账号，
    -- 此时复位与否都不影响策略求值；本地 GUC 在事务结束时也会自动失效）
    IF v_prev IS NOT NULL AND v_prev IS DISTINCT FROM NEW.tenant_id THEN
        PERFORM set_config('app.current_tenant', v_prev, true);
    END IF;

    IF v_count <> 1 THEN
        RAISE EXCEPTION '隔离归属违规：组织节点 % 的当前归属行数为 %，必须恰为 1（租户 %）',
            NEW.org_unit_id, v_count, NEW.tenant_id
            USING ERRCODE = '23514',
                  HINT = '变更归属须在同一事务内「闭合旧行（transaction_to=now()）+ 插入新行」';
    END IF;

    RETURN NULL;
END
$fn$;

DROP TRIGGER IF EXISTS tg_oim_single_current ON orgauth_org.org_isolation_membership;
CREATE CONSTRAINT TRIGGER tg_oim_single_current
    AFTER INSERT OR UPDATE ON orgauth_org.org_isolation_membership
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION orgauth_org.fn_oim_assert_single_current();

-- -----------------------------------------------------------------------------
-- ②c 新建组织节点的默认归属（ADR-015 D2）：BEFORE INSERT 唯一写入路径
--     规则：当前认知行（transaction_to='infinity'）插入 org_unit 时——
--       ① 该节点已有当前归属（新版本行）→ 不动，避免出现第二个真相；
--       ② 有父节点 → 继承父节点当前归属；
--          父关系在 orgauth_org.org_hierarchy（org_unit 没有 parent_id 列）；
--       ③ 无父节点 → 继承本租户 ROOT 隔离单元；
--       ④ 父节点无归属 / 租户无 ROOT → 报错拒绝插入（fail-closed），
--          绝不静默插入"无归属节点"（否则 /check 恒 ISOLATION_UNRESOLVED）。
--     说明：服务层不得再写 org_isolation_membership；本函数 + V25 回填/迁移脚本
--           是归属仅有的两个写入来源。函数 SECURITY DEFINER 并临时设置
--           app.current_tenant，保证在 FORCE RLS 下也能读到父归属与根单元。
--     幂等：CREATE OR REPLACE FUNCTION / DROP TRIGGER IF EXISTS。
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION orgauth_org.fn_org_unit_default_isolation_membership()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = orgauth_org, pg_temp
AS $fn$
DECLARE
    v_prev_tenant text;
    v_parent_id   varchar(32);
    v_unit_id     varchar(32);
    v_current     integer;
    v_mid         varchar(32);
    v_version     integer;
BEGIN
    -- 历史/闭合行不产生"当前归属"；当前归属只挂在当前认知行上
    IF NEW.transaction_to <> 'infinity'::timestamptz THEN
        RETURN NEW;
    END IF;

    v_prev_tenant := current_setting('app.current_tenant', true);
    IF v_prev_tenant IS DISTINCT FROM NEW.tenant_id THEN
        PERFORM set_config('app.current_tenant', NEW.tenant_id, true);
    END IF;

    -- 已有当前归属：新版本行不重复写（唯一写入路径，不做第二份真相）
    SELECT count(*) INTO v_current
      FROM orgauth_org.org_isolation_membership m
     WHERE m.tenant_id = NEW.tenant_id
       AND m.org_unit_id = NEW.org_unit_id
       AND m.transaction_to = 'infinity'::timestamptz;

    IF v_current > 1 THEN
        RAISE EXCEPTION '隔离归属违规：组织节点 % 已有 % 条当前归属（租户 %）',
            NEW.org_unit_id, v_current, NEW.tenant_id
            USING ERRCODE = '23514',
                  HINT = '先修复 org_isolation_membership 的重复当前行，再插入组织版本';
    END IF;

    IF v_current = 1 THEN
        IF v_prev_tenant IS NOT NULL AND v_prev_tenant IS DISTINCT FROM NEW.tenant_id THEN
            PERFORM set_config('app.current_tenant', v_prev_tenant, true);
        END IF;
        RETURN NEW;
    END IF;

    -- 父节点：org_unit 无 parent_id，关系在 org_hierarchy；多视图时取层级最浅的一条
    SELECT h.parent_id INTO v_parent_id
      FROM orgauth_org.org_hierarchy h
     WHERE h.tenant_id = NEW.tenant_id
       AND h.child_id = NEW.org_unit_id
       AND h.parent_id IS NOT NULL
       AND h.transaction_to = 'infinity'::timestamptz
     ORDER BY h.depth ASC, h.view_id ASC
     LIMIT 1;

    IF v_parent_id IS NOT NULL THEN
        SELECT m.isolation_unit_id INTO v_unit_id
          FROM orgauth_org.org_isolation_membership m
         WHERE m.tenant_id = NEW.tenant_id
           AND m.org_unit_id = v_parent_id
           AND m.transaction_to = 'infinity'::timestamptz
         LIMIT 1;

        IF v_unit_id IS NULL THEN
            RAISE EXCEPTION '隔离归属无法继承：组织节点 % 的父节点 % 在当前认知下没有归属行（租户 %）',
                NEW.org_unit_id, v_parent_id, NEW.tenant_id
                USING ERRCODE = '23514',
                      HINT = '先为父节点补当前归属，或显式迁移到目标隔离单元';
        END IF;
    ELSE
        SELECT u.isolation_unit_id INTO v_unit_id
          FROM orgauth_org.isolation_unit u
         WHERE u.tenant_id = NEW.tenant_id
           AND u.is_root
         LIMIT 1;

        IF v_unit_id IS NULL THEN
            RAISE EXCEPTION '隔离归属无法建立：租户 % 不存在 ROOT 隔离单元，拒绝插入组织节点 %（fail-closed）',
                NEW.tenant_id, NEW.org_unit_id
                USING ERRCODE = '23514',
                      HINT = '先执行 V25 回填，或为租户创建 unit_code=ROOT 的 isolation_unit';
        END IF;
    END IF;

    v_mid := 'OIM-' || substr(md5(NEW.tenant_id || ':' || NEW.org_unit_id), 1, 28);
    SELECT coalesce(max(version_no), 0) + 1 INTO v_version
      FROM orgauth_org.org_isolation_membership m
     WHERE m.membership_id = v_mid;

    INSERT INTO orgauth_org.org_isolation_membership
        (membership_id, tenant_id, org_unit_id, isolation_unit_id,
         version_no, record_status, valid_from, valid_to,
         transaction_from, transaction_to, created_by, updated_by)
    VALUES
        (v_mid, NEW.tenant_id, NEW.org_unit_id, v_unit_id,
         v_version, 'ACTIVE', NEW.valid_from, NEW.valid_to,
         now(), 'infinity'::timestamptz,
         coalesce(nullif(btrim(NEW.created_by), ''), 'SYSTEM'),
         coalesce(nullif(btrim(NEW.created_by), ''), 'SYSTEM'))
    ON CONFLICT DO NOTHING;

    IF v_prev_tenant IS NOT NULL AND v_prev_tenant IS DISTINCT FROM NEW.tenant_id THEN
        PERFORM set_config('app.current_tenant', v_prev_tenant, true);
    END IF;

    RETURN NEW;
END
$fn$;

REVOKE ALL ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership() FROM PUBLIC;
DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_app') THEN
        GRANT EXECUTE ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership() TO orgauth_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_migrator') THEN
        GRANT EXECUTE ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership() TO orgauth_migrator;
    END IF;
END
$do$;

DROP TRIGGER IF EXISTS tg_org_unit_default_isolation ON orgauth_org.org_unit;
CREATE TRIGGER tg_org_unit_default_isolation
    BEFORE INSERT ON orgauth_org.org_unit
    FOR EACH ROW
    EXECUTE FUNCTION orgauth_org.fn_org_unit_default_isolation_membership();

COMMENT ON FUNCTION orgauth_org.fn_org_unit_default_isolation_membership()
    IS 'ADR-015 D2：org_unit 当前行插入时自动写入唯一当前归属（继承父节点/ROOT，fail-closed）';

-- -----------------------------------------------------------------------------
-- ③ authz_org_isolation_snapshot：/check 隔离判定的唯一数据源（点查，不递归组织树）
--    跨 schema 只做逻辑引用（ADR-013 R10）：不建 tenant / isolation_unit 物理外键。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.authz_org_isolation_snapshot (
    tenant_id         VARCHAR(32) NOT NULL,
    org_unit_id       VARCHAR(32) NOT NULL,
    version_no        INT         NOT NULL,
    isolation_unit_id VARCHAR(32) NOT NULL,
    isolation_path    ltree       NOT NULL,
    record_status     VARCHAR(16) NOT NULL,
    valid_from        TIMESTAMPTZ NOT NULL,
    valid_to          TIMESTAMPTZ NOT NULL,
    transaction_from  TIMESTAMPTZ NOT NULL DEFAULT now(),
    transaction_to    TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    source_message_id VARCHAR(32) NULL,
    synced_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_aaois PRIMARY KEY (tenant_id, org_unit_id, version_no),
    CONSTRAINT ck_aaois_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_aaois_tx CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_aaois_version CHECK (version_no >= 1),
    CONSTRAINT ck_aaois_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'))
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_aaois_valid'
                      AND conrelid = 'orgauth_authz.authz_org_isolation_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_org_isolation_snapshot
            ADD CONSTRAINT ck_aaois_valid CHECK (valid_from < valid_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_aaois_tx'
                      AND conrelid = 'orgauth_authz.authz_org_isolation_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_org_isolation_snapshot
            ADD CONSTRAINT ck_aaois_tx CHECK (transaction_from < transaction_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_aaois_version'
                      AND conrelid = 'orgauth_authz.authz_org_isolation_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_org_isolation_snapshot
            ADD CONSTRAINT ck_aaois_version CHECK (version_no >= 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_aaois_status'
                      AND conrelid = 'orgauth_authz.authz_org_isolation_snapshot'::regclass) THEN
        ALTER TABLE orgauth_authz.authz_org_isolation_snapshot
            ADD CONSTRAINT ck_aaois_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'));
    END IF;
END
$do$;

-- 每个组织节点只有一个「当前」快照行（点查目标）
CREATE UNIQUE INDEX IF NOT EXISTS uk_aaois_current
    ON orgauth_authz.authz_org_isolation_snapshot (tenant_id, org_unit_id)
    WHERE transaction_to = 'infinity'::timestamptz;
-- 多单元租户的 ALL → ISOLATION 过滤器展开（GET /isolation-units/{id}/orgs）
CREATE INDEX IF NOT EXISTS idx_aaois_unit
    ON orgauth_authz.authz_org_isolation_snapshot (tenant_id, isolation_unit_id);

-- -----------------------------------------------------------------------------
-- ④ isolation_penetration_grant：穿透 = 显式授权（唯一载体，ADR-015 D5 / R2）
--    方向必须严格「上级 → 下级」，由应用侧写入时校验；本表只存 target_path 供判定复用。
--    跨 schema 只做逻辑引用（ADR-013 R10）：不建 isolation_unit 物理外键。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.isolation_penetration_grant (
    grant_id                 VARCHAR(32)  NOT NULL,
    tenant_id                VARCHAR(32)  NOT NULL,
    subject_type             VARCHAR(16)  NOT NULL DEFAULT 'PARTY',
    subject_id               VARCHAR(32)  NOT NULL,
    from_isolation_unit_id   VARCHAR(32)  NOT NULL,
    target_isolation_unit_id VARCHAR(32)  NOT NULL,
    target_path              ltree        NOT NULL,
    resource_type            VARCHAR(64)  NULL,
    reason                   VARCHAR(500) NOT NULL,
    approved_by              VARCHAR(32)  NOT NULL,
    valid_from               TIMESTAMPTZ  NOT NULL,
    valid_to                 TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    is_active                BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by               VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by               VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at               TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_ipg PRIMARY KEY (grant_id),
    -- v1.2 只启用 PARTY（角色级待 A2 集合机制统一承载，ADR-015 P2）
    CONSTRAINT ck_ipg_subject_type CHECK (subject_type IN ('PARTY', 'ROLE')),
    CONSTRAINT ck_ipg_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_ipg_target_not_blank CHECK (btrim(target_isolation_unit_id) <> ''),
    -- R2：穿透必须留痕，理由与批准人都不得为空白
    CONSTRAINT ck_ipg_reason CHECK (btrim(reason) <> ''),
    CONSTRAINT ck_ipg_approved_by CHECK (btrim(approved_by) <> '')
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ipg_subject_type'
                      AND conrelid = 'orgauth_authz.isolation_penetration_grant'::regclass) THEN
        ALTER TABLE orgauth_authz.isolation_penetration_grant
            ADD CONSTRAINT ck_ipg_subject_type CHECK (subject_type IN ('PARTY', 'ROLE'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ipg_valid'
                      AND conrelid = 'orgauth_authz.isolation_penetration_grant'::regclass) THEN
        ALTER TABLE orgauth_authz.isolation_penetration_grant
            ADD CONSTRAINT ck_ipg_valid CHECK (valid_from < valid_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ipg_target_not_blank'
                      AND conrelid = 'orgauth_authz.isolation_penetration_grant'::regclass) THEN
        ALTER TABLE orgauth_authz.isolation_penetration_grant
            ADD CONSTRAINT ck_ipg_target_not_blank CHECK (btrim(target_isolation_unit_id) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ipg_reason'
                      AND conrelid = 'orgauth_authz.isolation_penetration_grant'::regclass) THEN
        ALTER TABLE orgauth_authz.isolation_penetration_grant
            ADD CONSTRAINT ck_ipg_reason CHECK (btrim(reason) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ipg_approved_by'
                      AND conrelid = 'orgauth_authz.isolation_penetration_grant'::regclass) THEN
        ALTER TABLE orgauth_authz.isolation_penetration_grant
            ADD CONSTRAINT ck_ipg_approved_by CHECK (btrim(approved_by) <> '');
    END IF;
END
$do$;

-- 同一主体对同一目标单元的同一资源类型只允许一条有效授权（NULL 资源类型视为 '*'）
CREATE UNIQUE INDEX IF NOT EXISTS uk_ipg_subject
    ON orgauth_authz.isolation_penetration_grant
       (tenant_id, subject_type, subject_id, target_isolation_unit_id, COALESCE(resource_type, '*'));
-- 判定路径：主体命中的有效授权
CREATE INDEX IF NOT EXISTS idx_ipg_subject
    ON orgauth_authz.isolation_penetration_grant (tenant_id, subject_id, subject_type)
    WHERE is_active;

-- -----------------------------------------------------------------------------
-- ⑤ 判定日志补三列（可空；catalog-only，带等锁；同 V24 的锁口径）
--    /check 出口恒写两单元 + grant_id，穿透次数可直接 count(*) 而不解析 JSONB。
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_decision_log
    ADD COLUMN IF NOT EXISTS subject_isolation_unit_id  VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS resource_isolation_unit_id VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS penetration_grant_id       VARCHAR(32) NULL;
RESET lock_timeout;

CREATE INDEX IF NOT EXISTS idx_adl_penetration
    ON orgauth_authz.authz_decision_log (tenant_id, created_at DESC)
    WHERE penetration_grant_id IS NOT NULL;

-- -----------------------------------------------------------------------------
-- ⑥ 回填（幂等；ADR-015 §8.1）：每租户 1 个根单元 ROOT，org_unit 当前行全部归属到根，
--    并就地补齐 authz 快照当前行（否则隔离判定对存量节点恒为 ISOLATED_UNRESOLVED）。
--    按租户循环并设置本地 app.current_tenant：首次执行时表尚未开 RLS，重复执行时已开，
--    两种情形都能通过 WITH CHECK；事务结束自动复位。
--    注：新建组织节点的「默认继承父节点当前单元」由 ②c 的 BEFORE INSERT 触发器
--        统一完成（唯一写入路径）；本节只对既有存量做单根回填。
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    r_tenant   record;
    v_root_id  VARCHAR(32);
BEGIN
    FOR r_tenant IN SELECT tenant_id FROM orgauth_core.tenant ORDER BY tenant_id LOOP
        PERFORM set_config('app.current_tenant', r_tenant.tenant_id, true);

        -- 6.1 根单元：ROOT 为保留字，业务不得占用（uk_iu_code 租户内唯一）
        SELECT u.isolation_unit_id INTO v_root_id
          FROM orgauth_org.isolation_unit u
         WHERE u.tenant_id = r_tenant.tenant_id
           AND u.is_root
         LIMIT 1;

        IF v_root_id IS NULL THEN
            v_root_id := 'IU-ROOT-' || CASE
                WHEN length(r_tenant.tenant_id) <= 24 THEN r_tenant.tenant_id
                ELSE substr(md5(r_tenant.tenant_id), 1, 24)
            END;

            INSERT INTO orgauth_org.isolation_unit
                (isolation_unit_id, tenant_id, unit_code, unit_name,
                 parent_unit_id, path, depth, is_root, is_active)
            VALUES
                (v_root_id, r_tenant.tenant_id, 'ROOT', '隔离根单元',
                 NULL, 'ROOT'::ltree, 1, TRUE, TRUE)
            ON CONFLICT DO NOTHING;

            SELECT u.isolation_unit_id INTO v_root_id
              FROM orgauth_org.isolation_unit u
             WHERE u.tenant_id = r_tenant.tenant_id
               AND u.is_root
             LIMIT 1;

            IF v_root_id IS NULL THEN
                RAISE EXCEPTION 'V25 回填失败：租户 % 的根隔离单元未建立', r_tenant.tenant_id;
            END IF;
        END IF;

        -- 6.2 归属：只为「当前认知行」建一条当前归属（历史版本行共用一个 org_unit_id，
        --     不能各插一条 transaction_to='infinity'，否则违反 uk_oim_current）
        INSERT INTO orgauth_org.org_isolation_membership
            (membership_id, tenant_id, org_unit_id, isolation_unit_id,
             version_no, record_status, valid_from, valid_to,
             transaction_from, transaction_to)
        SELECT DISTINCT ON (u.tenant_id, u.org_unit_id)
               'OIM-' || substr(md5(u.tenant_id || ':' || u.org_unit_id), 1, 28),
               u.tenant_id, u.org_unit_id, v_root_id,
               1, 'ACTIVE', u.valid_from, u.valid_to,
               now(), 'infinity'::timestamptz
          FROM orgauth_org.org_unit u
         WHERE u.tenant_id = r_tenant.tenant_id
           AND u.transaction_to = 'infinity'::timestamptz
           AND NOT EXISTS (
                   SELECT 1 FROM orgauth_org.org_isolation_membership m
                    WHERE m.tenant_id = u.tenant_id
                      AND m.org_unit_id = u.org_unit_id)
         ORDER BY u.tenant_id, u.org_unit_id, u.version_no DESC
        ON CONFLICT DO NOTHING;

        -- 6.3 快照：与当前归属一一对应的当前快照行
        INSERT INTO orgauth_authz.authz_org_isolation_snapshot
            (tenant_id, org_unit_id, version_no, isolation_unit_id, isolation_path,
             record_status, valid_from, valid_to,
             transaction_from, transaction_to, source_message_id, synced_at)
        SELECT m.tenant_id, m.org_unit_id,
               coalesce((SELECT max(s.version_no)
                           FROM orgauth_authz.authz_org_isolation_snapshot s
                          WHERE s.tenant_id = m.tenant_id
                            AND s.org_unit_id = m.org_unit_id), 0) + 1,
               m.isolation_unit_id, iu.path,
               'ACTIVE', m.valid_from, m.valid_to,
               now(), 'infinity'::timestamptz, NULL, now()
          FROM orgauth_org.org_isolation_membership m
          JOIN orgauth_org.isolation_unit iu
            ON iu.tenant_id = m.tenant_id
           AND iu.isolation_unit_id = m.isolation_unit_id
         WHERE m.tenant_id = r_tenant.tenant_id
           AND m.transaction_to = 'infinity'::timestamptz
           AND NOT EXISTS (
                   SELECT 1 FROM orgauth_authz.authz_org_isolation_snapshot s
                    WHERE s.tenant_id = m.tenant_id
                      AND s.org_unit_id = m.org_unit_id
                      AND s.transaction_to = 'infinity'::timestamptz)
        ON CONFLICT DO NOTHING;
    END LOOP;
END
$do$;

-- -----------------------------------------------------------------------------
-- ⑦ RLS：四表逐一 ENABLE + FORCE，策略同时给 USING 与 WITH CHECK
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_org.isolation_unit ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.isolation_unit FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_isolation_unit_tenant ON orgauth_org.isolation_unit;
CREATE POLICY p_isolation_unit_tenant ON orgauth_org.isolation_unit
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_isolation_membership ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_isolation_membership FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_oim_tenant ON orgauth_org.org_isolation_membership;
CREATE POLICY p_oim_tenant ON orgauth_org.org_isolation_membership
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.authz_org_isolation_snapshot ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_org_isolation_snapshot FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_aaois_tenant ON orgauth_authz.authz_org_isolation_snapshot;
CREATE POLICY p_aaois_tenant ON orgauth_authz.authz_org_isolation_snapshot
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.isolation_penetration_grant ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.isolation_penetration_grant FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_ipg_tenant ON orgauth_authz.isolation_penetration_grant;
CREATE POLICY p_ipg_tenant ON orgauth_authz.isolation_penetration_grant
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- -----------------------------------------------------------------------------
-- ⑧ 授权：双角色各一份（TD-006：只测一个角色 = 没测）；不授 DELETE / TRUNCATE
--    orgauth_audit 沿用 V7 的只读口径（审计角色 BYPASSRLS 跨租户排障）
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_org.isolation_unit           TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_org.isolation_unit           TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_org.org_isolation_membership TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_org.org_isolation_membership TO orgauth_migrator;

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_org_isolation_snapshot TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_org_isolation_snapshot TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.isolation_penetration_grant  TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.isolation_penetration_grant  TO orgauth_migrator;

-- 审计角色只读（角色由 V7 创建；单独重跑本文件时可能不存在，故判存在再授）
DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_audit') THEN
        GRANT SELECT ON orgauth_org.isolation_unit                TO orgauth_audit;
        GRANT SELECT ON orgauth_org.org_isolation_membership      TO orgauth_audit;
        GRANT SELECT ON orgauth_authz.authz_org_isolation_snapshot TO orgauth_audit;
        GRANT SELECT ON orgauth_authz.isolation_penetration_grant  TO orgauth_audit;
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- ⑨ 注释（机制说明；不写入任何客户口径）
-- -----------------------------------------------------------------------------
COMMENT ON TABLE orgauth_org.isolation_unit
    IS 'ADR-015 隔离单元：树形、不可移动/不可删除；层级只用于治理与展示，不产生授权效果';
COMMENT ON COLUMN orgauth_org.isolation_unit.path
    IS 'ltree 路径；depth=nlevel(path)；单元不可移动，故快照中的 path 永不失效（ADR-009：label 用 ID）';
COMMENT ON COLUMN orgauth_org.isolation_unit.is_root
    IS '租户根单元；同租户仅 1 个（uk_iu_one_root）；unit_code=ROOT 为保留字';

COMMENT ON TABLE orgauth_org.org_isolation_membership
    IS 'ADR-015 组织节点→隔离单元归属（双时态）：当前归属由 uk_oim_current + DEFERRABLE 约束触发器保证恰为 1 行';
COMMENT ON COLUMN orgauth_org.org_isolation_membership.org_unit_id
    IS '逻辑外键 → orgauth_org.org_unit.org_unit_id（该表主键含 version_no，不建物理外键）';

COMMENT ON TABLE orgauth_authz.authz_org_isolation_snapshot
    IS 'ADR-015 /check 隔离判定唯一数据源：两次主键点查，不递归组织树、判定路径不出现 orgauth_org.';
COMMENT ON COLUMN orgauth_authz.authz_org_isolation_snapshot.isolation_unit_id
    IS '逻辑引用 → orgauth_org.isolation_unit（ADR-013 R10：authz 侧不建跨 schema 物理外键）';

COMMENT ON TABLE orgauth_authz.isolation_penetration_grant
    IS 'ADR-015 穿透授权：显式、带理由与批准人（R2）；方向必须严格上级→下级；层级向上包含不产生穿透';
COMMENT ON COLUMN orgauth_authz.isolation_penetration_grant.target_path
    IS '目标单元路径冗余（逻辑引用 → orgauth_org.isolation_unit.path），供 /check 做 <@ 方向校验';
COMMENT ON COLUMN orgauth_authz.isolation_penetration_grant.resource_type
    IS '可选资源类型；NULL 等价于全类型（唯一索引中按 * 归一）';
COMMENT ON COLUMN orgauth_authz.isolation_penetration_grant.subject_type
    IS 'PARTY / ROLE；v1.2 只启用 PARTY（角色级待 A2 集合机制统一承载）';
