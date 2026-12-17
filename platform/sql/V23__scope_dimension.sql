-- =============================================================================
-- V23 · scope_dimension（授权维度定义）
--
-- 依据：产品路线裁决 v2.0（D1）与 ADR-014。
-- 目的：提供"维度定义能力"——一个维度 = 编码/名称 + 绑定的组织视图 + 数据域边界。
--
-- 设计约束（评审已确认）：
--   · 只给机制，不给语义：本文件不内置任何具体口径名，也不含示例数据；
--   · 维度编码租户内唯一，且不得为空白；
--   · `default` 为保留字，不得作为业务维度入库：0 维过渡态的保留维度由判定侧合成，
--     只用于响应回显、不查库、不参与授权；禁止写入本表（不加 CHECK，约束在 API 层）；
--   · 与其它业务表一致：ENABLE + FORCE RLS，按 app.current_tenant 隔离；
--   · run-all.ps1 可能重复执行，本文件必须幂等；PG 的 ADD CONSTRAINT 不支持
--     IF NOT EXISTS，故统一用 DO 块判存在；
--   · 不授 DELETE / TRUNCATE（与全平台"禁止物理删除"一致）。
--
-- 评审回写（v1.1 回溯评审 #8，低危）：view_id 指 orgauth_org.org_view_definition，
-- 但 authz 不得跨 schema 建物理外键（TD-007 边界 / ScopeDimensionAdminMapper）；
-- 本文件改为【逻辑外键】：存在性由 orgauth_authz.authz_org_view_snapshot 校验
-- （selectActiveViewId）。已部署环境若已建出 fk_sd_view，属历史遗留，
-- 不影响功能，按 TD-007 收尾统一处理；本文件不再新建该约束。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- 1. 表结构
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.scope_dimension (
    dimension_id   VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(32)  NOT NULL,
    dimension_code VARCHAR(64)  NOT NULL,
    dimension_name VARCHAR(200) NOT NULL,
    view_id        VARCHAR(32)  NULL,
    data_domain    VARCHAR(64)  NULL,
    is_active      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by     VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_scope_dimension PRIMARY KEY (dimension_id),
    CONSTRAINT fk_sd_tenant FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id),
    -- 逻辑外键：view_id 指向 orgauth_org.org_view_definition，
    -- 由 orgauth_authz.authz_org_view_snapshot 校验存在性（TD-007 / ADR-013 边界）。
    CONSTRAINT uk_sd_tenant_code UNIQUE (tenant_id, dimension_code),
    CONSTRAINT ck_sd_dimension_code_not_blank CHECK (btrim(dimension_code) <> '')
);

-- -----------------------------------------------------------------------------
-- 2. 约束补齐（幂等；兼容"表已存在但约束缺失"的中间态）
-- -----------------------------------------------------------------------------
DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'fk_sd_tenant'
          AND conrelid = 'orgauth_authz.scope_dimension'::regclass
    ) THEN
        ALTER TABLE orgauth_authz.scope_dimension
            ADD CONSTRAINT fk_sd_tenant
            FOREIGN KEY (tenant_id) REFERENCES orgauth_core.tenant (tenant_id);
    END IF;
END
$do$;

DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'uk_sd_tenant_code'
          AND conrelid = 'orgauth_authz.scope_dimension'::regclass
    ) THEN
        ALTER TABLE orgauth_authz.scope_dimension
            ADD CONSTRAINT uk_sd_tenant_code UNIQUE (tenant_id, dimension_code);
    END IF;
END
$do$;

DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_sd_dimension_code_not_blank'
          AND conrelid = 'orgauth_authz.scope_dimension'::regclass
    ) THEN
        ALTER TABLE orgauth_authz.scope_dimension
            ADD CONSTRAINT ck_sd_dimension_code_not_blank
            CHECK (btrim(dimension_code) <> '');
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- 3. RLS（ENABLE + FORCE，策略含 USING 与 WITH CHECK）
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.scope_dimension ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.scope_dimension FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_sd_tenant ON orgauth_authz.scope_dimension;
CREATE POLICY p_sd_tenant ON orgauth_authz.scope_dimension
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- -----------------------------------------------------------------------------
-- 4. 授权：应用角色与迁移角色各一份；不授 DELETE / TRUNCATE
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.scope_dimension TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.scope_dimension TO orgauth_migrator;

-- -----------------------------------------------------------------------------
-- 5. 注释（只描述机制，不写入任何口径名）
-- -----------------------------------------------------------------------------
COMMENT ON TABLE orgauth_authz.scope_dimension
    IS '授权维度定义：维度编码/名称 + 绑定的组织视图 + 数据域边界；不内置任何具体口径名';
COMMENT ON COLUMN orgauth_authz.scope_dimension.dimension_id
    IS '维度ID（雪花ID转字符串，主键，不可修改）';
COMMENT ON COLUMN orgauth_authz.scope_dimension.dimension_code
    IS '维度编码（租户内唯一、不可空白；default 为保留字，不得作为业务维度入库；具体取值由租户配置，迁移不预置）';
COMMENT ON COLUMN orgauth_authz.scope_dimension.dimension_name
    IS '维度显示名';
COMMENT ON COLUMN orgauth_authz.scope_dimension.view_id
    IS '绑定的组织视图（逻辑外键 → orgauth_org.org_view_definition.view_id，靠 authz_org_view_snapshot 校验；不建跨 schema 物理外键）；列可 NULL 仅为存量行兼容，新维度由 API 强制必填，NULL 维度在判定侧一律 DENY';
COMMENT ON COLUMN orgauth_authz.scope_dimension.data_domain
    IS '数据域边界声明（由配置方填写，内核不解释其语义），可空';
COMMENT ON COLUMN orgauth_authz.scope_dimension.is_active
    IS '是否启用；停用后不参与维度解析';
