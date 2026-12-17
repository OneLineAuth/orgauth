-- =============================================================================
-- V33 · 字段级访问规则（v1.3 S3｜字段级权限机制）
--
-- 依据：ADR-014 I2/I4 + 产品路线裁决 v2.0
--
-- 内核只回答"这个字段该不该给、该不该脱敏"，**不实现任何脱敏算法**：
--   access 只有三个机制值：
--     FULL    = 原值可见
--     MASKED  = 需要脱敏（怎么脱敏由数据网关/业务方决定，内核不提供算法）
--     HIDDEN  = 不给（字段不出现在响应数据里）
--   FULL / MASKED / HIDDEN 是机制值，不是业务值；本表不得出现业务分类值。
--
-- 字段名只存在于数据行（field_pattern），**不进代码、不进迁移**：
--   客户的具体业务字段属于客户语义，由客户在运行期写入本表；
--   内核只按 role_id / permission_id + resource_type 读取规则并合成策略。
--
-- 未声明 = 最严：
--   某字段没有命中任何规则 → 响应的 field_policy.uncovered = HIDDEN，
--   而不是"未声明即可见"。没有任何规则时 fields 为空、uncovered 仍为 HIDDEN。
--
-- 冲突取严（同字段多条规则）：
--   HIDDEN > MASKED > FULL。多个角色/权限同时命中同一 field_pattern 时，
--   内核取最严值；不存在"后写覆盖""取并集放行"。
--
-- 与行过滤、集合、时间窗互不干扰：
--   本表只影响响应的 field_policy；不参与 row_filters 合成，也不改变
--   scope_policy / authz_collection / role_assignment.time_window 的语义。
--
-- 设计约束（与 V22/V27/V31/V32 一致）：
--   · 只新增一张表，不改任何现有表/列（只增不改）
--   · run-all.ps1 可能重复执行，本文件必须幂等
--   · PG 的 ADD CONSTRAINT 不支持 IF NOT EXISTS，必须用 DO 块判存在
--   · 双角色授权 + 审计只读；不授 DELETE / TRUNCATE
-- =============================================================================

-- -----------------------------------------------------------------------------
-- ① 规则表
--    role_id / permission_id 二选一：规则既可以挂在角色上（角色全域），
--    也可以挂在权限上（同一角色在不同 action 下字段口径不同）。
--    两者同时为空或多填一行都无法表达"这条规则授给谁"，必须拒绝。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.field_access_rule (
    field_rule_id    VARCHAR(32)  NOT NULL,
    tenant_id        VARCHAR(32)  NOT NULL,
    role_id          VARCHAR(32)  NULL,
    permission_id    VARCHAR(32)  NULL,
    resource_type    VARCHAR(64)  NOT NULL,
    field_pattern    VARCHAR(128) NOT NULL,
    access           VARCHAR(8)   NOT NULL,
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

    CONSTRAINT pk_far PRIMARY KEY (field_rule_id, version_no),
    -- 机制值只有三个；**严禁**追加业务分类（I2 / 「禁止内置字段名」）
    CONSTRAINT ck_far_access CHECK (access IN ('FULL', 'MASKED', 'HIDDEN')),
    -- role 与 permission 必须恰好一个非空（"二选一"，不是"至少一个"）
    CONSTRAINT ck_far_principal CHECK ((role_id IS NOT NULL) <> (permission_id IS NOT NULL)),
    CONSTRAINT ck_far_resource CHECK (btrim(resource_type) <> ''),
    CONSTRAINT ck_far_pattern CHECK (btrim(field_pattern) <> ''),
    CONSTRAINT ck_far_valid CHECK (valid_from < valid_to),
    CONSTRAINT ck_far_tx CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_far_version CHECK (version_no >= 1),
    CONSTRAINT ck_far_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'))
);

-- 幂等补齐：若表已存在但约束缺失（历史环境/半失败迁移），逐个补，不重复加。
DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_access'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_access CHECK (access IN ('FULL', 'MASKED', 'HIDDEN'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_principal'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_principal CHECK ((role_id IS NOT NULL) <> (permission_id IS NOT NULL));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_resource'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_resource CHECK (btrim(resource_type) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_pattern'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_pattern CHECK (btrim(field_pattern) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_valid'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_valid CHECK (valid_from < valid_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_tx'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_tx CHECK (transaction_from < transaction_to);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_version'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_version CHECK (version_no >= 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_far_status'
                      AND conrelid = 'orgauth_authz.field_access_rule'::regclass) THEN
        ALTER TABLE orgauth_authz.field_access_rule
            ADD CONSTRAINT ck_far_status CHECK (record_status IN ('PLANNED', 'ACTIVE', 'SUPERSEDED'));
    END IF;
END
$do$;

-- 判定热路径：给定 resource_type + 本次命中角色的 role_id 批量取规则。
CREATE INDEX IF NOT EXISTS idx_far_role
    ON orgauth_authz.field_access_rule (tenant_id, resource_type, role_id)
    WHERE transaction_to = 'infinity'::timestamptz AND role_id IS NOT NULL;

-- 判定热路径：给定 resource_type + 本次命中权限的 permission_id 批量取规则。
CREATE INDEX IF NOT EXISTS idx_far_permission
    ON orgauth_authz.field_access_rule (tenant_id, resource_type, permission_id)
    WHERE transaction_to = 'infinity'::timestamptz AND permission_id IS NOT NULL;

-- 管理端：按角色/权限列出全部规则（含历史轴）。
CREATE INDEX IF NOT EXISTS idx_far_tenant
    ON orgauth_authz.field_access_rule (tenant_id, resource_type);

-- -----------------------------------------------------------------------------
-- ② RLS：ENABLE + FORCE，策略同时给 USING 与 WITH CHECK
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.field_access_rule ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.field_access_rule FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_far_tenant ON orgauth_authz.field_access_rule;
CREATE POLICY p_far_tenant ON orgauth_authz.field_access_rule
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- -----------------------------------------------------------------------------
-- ③ 双角色授权（TD-006）
--    orgauth_app：运行期读取规则；客户语义由管理端写入 → 需要 INSERT/UPDATE。
--    orgauth_migrator：迁移/回填同样需要读写。
--    orgauth_audit：排障只读。
--    只授 SELECT/INSERT/UPDATE，不授 DELETE/TRUNCATE（判定事实不物理删除）。
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.field_access_rule TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.field_access_rule TO orgauth_migrator;

DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_audit') THEN
        GRANT SELECT ON orgauth_authz.field_access_rule TO orgauth_audit;
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- ④ 注释（只描述机制，不写任何具体字段名/客户口径）
-- -----------------------------------------------------------------------------
COMMENT ON TABLE orgauth_authz.field_access_rule
    IS 'v1.3 S3 字段级访问规则：FULL/MASKED/HIDDEN 为机制值；字段名只在数据行；无规则=uncovered HIDDEN；冲突取严 HIDDEN>MASKED>FULL。';
COMMENT ON COLUMN orgauth_authz.field_access_rule.role_id
    IS '授权对象之一（与 permission_id 二选一）：规则仅对本次判定实际命中的该角色生效。';
COMMENT ON COLUMN orgauth_authz.field_access_rule.permission_id
    IS '授权对象之一（与 role_id 二选一）：规则仅对本次判定实际命中的该权限生效。';
COMMENT ON COLUMN orgauth_authz.field_access_rule.resource_type
    IS '资源类型（机制键，来自请求 resource.type）；不内置任何资源类型取值。';
COMMENT ON COLUMN orgauth_authz.field_access_rule.field_pattern
    IS '字段模式（客户语义，只在数据行）：内核不解释业务含义；仅原样回带到 field_policy.fields[].field。';
COMMENT ON COLUMN orgauth_authz.field_access_rule.access
    IS '机制值：FULL=原值可见 / MASKED=需脱敏（算法由数据网关实现，内核不提供）/ HIDDEN=不给。未声明字段按 HIDDEN。';

-- -----------------------------------------------------------------------------
-- ⑤ 迁移自检（只断言结构，不改数据）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    v_rls boolean;
BEGIN
    SELECT c.relrowsecurity AND c.relforcerowsecurity INTO v_rls
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_authz'
       AND c.relname = 'field_access_rule';

    IF v_rls IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'V33 自检失败：field_access_rule 的 RLS 未同时 ENABLE+FORCE';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_far_access'
          AND conrelid = 'orgauth_authz.field_access_rule'::regclass
    ) THEN
        RAISE EXCEPTION 'V33 自检失败：field_access_rule.access 的机制值约束缺失';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_far_principal'
          AND conrelid = 'orgauth_authz.field_access_rule'::regclass
    ) THEN
        RAISE EXCEPTION 'V33 自检失败：field_access_rule 的 role_id/permission_id 二选一约束缺失';
    END IF;
END
$do$;
