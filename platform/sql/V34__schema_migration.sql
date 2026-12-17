-- =============================================================================
-- V34 · 迁移版本台账（schema_migration）
--
-- 为什么要有这张表：
--   同一个问题已经踩过两次——压测环境 5xx、开发库缺 V31–V33。原因都不是迁移
--   脚本写错，而是**某个库悄悄落后于 platform/sql 的迁移清单**，而没有任何地方
--   记录"这个库到底跑到哪个版本"。Flyway history 只存在于走 Flyway 的环境；
--   本仓库的实际入口是 run-all.ps1（psql 直跑），所以必须自带台账。
--
-- 语义（与 run-all.ps1 的写入约定，二者必须同步）：
--   · 每成功执行一个 V*.sql，run-all.ps1 立刻插入一行；
--   · 写入语句固定为 INSERT ... ON CONFLICT (version) DO NOTHING；
--     因此对已有库重跑一次 run-all 就会把历史版本补齐，不需要手工 backfill；
--   · version 取文件名里的 V 号（如 V31），filename 记实际文件名；
--   · checksum 是文件内容的 sha256（小写 hex），可空：空表示"该行由旧环境补登，
--     未做内容指纹"；有值时可用于发现"文件被改过但版本号没变"。
--
-- 为什么**不**做 RLS（对仓库惯例的明确例外，理由）：
--   1) 本表没有 tenant_id，也不属于任何业务域——它是"这个数据库自身的迁移状态"，
--      是实例级（per-database）基础设施元数据，不存在按租户隔离的语义；
--   2) 台账的全部读取方是 DBA / CI / 一致性校验脚本，它们必须在**不设置**
--      app.current_tenant 的情况下看到全量行。若套用 FORCE RLS + tenant 策略，
--      漏设会话变量时台账会"看起来是空的"，反而把"落后"伪装成"已齐平"，
--      与建这张表的目的直接相反；
--   3) 写入方只有迁移角色（run-all 的连接账号），运行期应用不需要访问。
--   因此：不 ENABLE RLS，不做租户策略；改为"最小授权 + 不授 DELETE/TRUNCATE"，
--   并在下方用自检断言 RLS 确实处于关闭状态（防止后人"按惯例"补上策略）。
--
-- 幂等：run-all.ps1 可重复执行。CREATE TABLE / CREATE INDEX IF NOT EXISTS；
--       约束用 DO 块判存在（PG 的 ADD CONSTRAINT 不支持 IF NOT EXISTS）。
-- =============================================================================

-- 极端情况下本文件被单独执行时，schema 可能还不存在（正常由 V1 建）。
CREATE SCHEMA IF NOT EXISTS orgauth_core;

-- -----------------------------------------------------------------------------
-- ① 台账表
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_core.schema_migration (
    version    VARCHAR(16)  NOT NULL,
    filename   VARCHAR(128) NOT NULL,
    checksum   CHAR(64)     NULL,
    applied_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    applied_by VARCHAR(64)  NOT NULL DEFAULT current_user,

    CONSTRAINT pk_schema_migration PRIMARY KEY (version),
    -- 版本号形态固定为 V + 数字，避免出现 "31" / "v31" / "V31__x.sql" 等别名
    CONSTRAINT ck_sm_version  CHECK (version ~ '^V[0-9]+$'),
    CONSTRAINT ck_sm_filename CHECK (btrim(filename) <> ''),
    -- sha256 十六进制；NULL 允许（旧环境补登时可能没有指纹）
    CONSTRAINT ck_sm_checksum CHECK (checksum IS NULL OR checksum ~ '^[0-9a-f]{64}$')
);

-- 幂等补齐：表已存在但约束缺失（历史环境/半失败迁移）时逐个补，不重复加。
DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'pk_schema_migration'
                      AND conrelid = 'orgauth_core.schema_migration'::regclass) THEN
        ALTER TABLE orgauth_core.schema_migration
            ADD CONSTRAINT pk_schema_migration PRIMARY KEY (version);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_sm_version'
                      AND conrelid = 'orgauth_core.schema_migration'::regclass) THEN
        ALTER TABLE orgauth_core.schema_migration
            ADD CONSTRAINT ck_sm_version CHECK (version ~ '^V[0-9]+$');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_sm_filename'
                      AND conrelid = 'orgauth_core.schema_migration'::regclass) THEN
        ALTER TABLE orgauth_core.schema_migration
            ADD CONSTRAINT ck_sm_filename CHECK (btrim(filename) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_sm_checksum'
                      AND conrelid = 'orgauth_core.schema_migration'::regclass) THEN
        ALTER TABLE orgauth_core.schema_migration
            ADD CONSTRAINT ck_sm_checksum CHECK (checksum IS NULL OR checksum ~ '^[0-9a-f]{64}$');
    END IF;
END
$do$;

-- 排障辅助：按应用时间看最近跑了哪些迁移（DBA 工单里常用）
CREATE INDEX IF NOT EXISTS idx_sm_applied_at
    ON orgauth_core.schema_migration (applied_at DESC);

-- -----------------------------------------------------------------------------
-- ② 授权（最小权限；本表不做 RLS）
--    orgauth_migrator：run-all / 补登台账的写入方 → SELECT / INSERT / UPDATE
--    orgauth_audit   ：排障只读
--    orgauth_app     ：不授（运行期应用没有理由读迁移台账）
--    任何角色都不授 DELETE / TRUNCATE：台账是审计事实，不允许物理删除。
--    角色由 V7 创建；V34 若被单独提前执行，用 DO 判存在避免报错。
-- -----------------------------------------------------------------------------
DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_migrator') THEN
        GRANT SELECT, INSERT, UPDATE ON orgauth_core.schema_migration TO orgauth_migrator;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_audit') THEN
        GRANT SELECT ON orgauth_core.schema_migration TO orgauth_audit;
    END IF;
    -- V7 的 GRANT ... ON ALL TABLES / 默认权限会给 orgauth_app 自动下发读写。
    -- 台账是 DBA/CI 的元数据，运行期应用没有理由读它；这里显式收回，把"最小权限"
    -- 从注释变成事实（V27 对快照表也用了同样的 REVOKE 手法）。
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_app') THEN
        REVOKE ALL ON orgauth_core.schema_migration FROM orgauth_app;
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- ③ 注释（说明"为什么这行存在"，而不是复述列名）
-- -----------------------------------------------------------------------------
COMMENT ON TABLE orgauth_core.schema_migration
    IS '迁移版本台账：每个数据库自己记录已成功执行的 V*.sql。run-all.ps1 每成功执行一个文件即插入一行（ON CONFLICT DO NOTHING），旧库重跑一次 run-all 即自动补齐。故意不做 RLS：无 tenant_id、实例级元数据，且一致性校验必须在未设置 app.current_tenant 时可见。';
COMMENT ON COLUMN orgauth_core.schema_migration.version
    IS '迁移版本号，取自文件名（如 V31）；主键，同一版本只允许一行。';
COMMENT ON COLUMN orgauth_core.schema_migration.filename
    IS '实际执行的文件名（如 V31__decision_log_spi_used.sql），用于对照目录。';
COMMENT ON COLUMN orgauth_core.schema_migration.checksum
    IS '文件内容 sha256（小写 hex），可空；空表示旧环境补登、无内容指纹。';
COMMENT ON COLUMN orgauth_core.schema_migration.applied_at
    IS '该版本被成功执行（或补登）的时间。';
COMMENT ON COLUMN orgauth_core.schema_migration.applied_by
    IS '执行/补登的数据库角色；run-all 使用其连接账号。';

-- -----------------------------------------------------------------------------
-- ④ 迁移自检（只断言结构，不改数据）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    v_cols int;
    v_rls  boolean;
BEGIN
    SELECT count(*) INTO v_cols
      FROM information_schema.columns
     WHERE table_schema = 'orgauth_core'
       AND table_name = 'schema_migration'
       AND column_name IN ('version', 'filename', 'checksum', 'applied_at', 'applied_by');
    IF v_cols <> 5 THEN
        RAISE EXCEPTION 'V34 自检失败：schema_migration 列不完整（期望 5，实际 %）', v_cols;
    END IF;

    SELECT c.relrowsecurity OR c.relforcerowsecurity INTO v_rls
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_core'
       AND c.relname = 'schema_migration';
    -- 本表刻意不做 RLS（理由见文件头）。若被误加策略，这里必须立刻失败：
    -- 否则漏设 app.current_tenant 时台账会返回 0 行，把"落后"伪装成"齐平"。
    IF v_rls IS DISTINCT FROM FALSE THEN
        RAISE EXCEPTION 'V34 自检失败：schema_migration 不应启用 RLS（实例级台账，无 tenant_id）';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'pk_schema_migration'
                      AND conrelid = 'orgauth_core.schema_migration'::regclass) THEN
        RAISE EXCEPTION 'V34 自检失败：schema_migration 主键缺失';
    END IF;
END
$do$;
