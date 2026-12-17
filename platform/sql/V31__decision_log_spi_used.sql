-- =============================================================================
-- V31 · 判定日志补 "L2 扩展点参与留痕" 列（spi_used）
--
-- 依据：L2 扩展点框架 + ADR-014 §2
-- 目的：让决策日志能独立回答
--   ① 这次判定到底有哪些 SPI 参与了（哪个实现类）
--   ② 每个实现耗时多少（是否已经逼近 50ms 预算）
--   ③ 是否降级、降级原因（超时 / 异常 / null / 身份不一致 / 空集）
--
-- 设计约束（与 V22/V27 一致）：
--   · 只加可空列，不改任何现有列的类型与语义（只增不改）
--   · run-all.ps1 可能重复执行，本文件必须幂等
--   · PG 的 ADD CONSTRAINT 不支持 IF NOT EXISTS，必须用 DO 块判存在
--   · VALIDATE CONSTRAINT 不放在本文件：存量行该列全为 NULL，校验无收益
--   · 判定结果**不依赖**本列：日志写失败绝不改变 decision（既有取舍）
--
-- 为什么是 JSON 数组而不是拆 4 组列：
--   扩展点参与是"0..4 条、结构相同"的重复事实，拆列要么写死四个扩展点（新增 SPI 就要改表），
--   要么留下大量 NULL 列。索引也不需要：排障按 tenant + 时间点查，不按 spi 聚合。
--
-- 目标表：orgauth_authz.authz_decision_log（按月 RANGE 分区，分区键 created_at）
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 1. 加列（带超时保护）
--    ADD COLUMN 会沿分区父表向每个分区（含 default）逐取 ACCESS EXCLUSIVE；
--    操作本身是 catalog-only，但排队风险真实存在，故限制等锁时间。
-- ---------------------------------------------------------------------------
SET lock_timeout = '3s';

ALTER TABLE orgauth_authz.authz_decision_log
    ADD COLUMN IF NOT EXISTS spi_used JSONB NULL;

RESET lock_timeout;

-- ---------------------------------------------------------------------------
-- 2. 形态约束（NOT VALID，幂等）
--    spi_used 必须是 JSON 数组（每个元素一个扩展点调用）或 NULL。
--    不约束元素内部字段：元素结构随 SPI 演进（如未来加 contract_version），
--    用 CHECK 锁死字段会让"接口只增不改"变成改 DDL。
--    但**形态**必须锁：一个对象/标量会让消费方无法按统一形状遍历。
-- ---------------------------------------------------------------------------
DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_adl_spi_used_shape'
          AND conrelid = 'orgauth_authz.authz_decision_log'::regclass
    ) THEN
        ALTER TABLE orgauth_authz.authz_decision_log
            ADD CONSTRAINT ck_adl_spi_used_shape
            CHECK (spi_used IS NULL OR jsonb_typeof(spi_used) = 'array')
            NOT VALID;
    END IF;
END
$do$;

-- ---------------------------------------------------------------------------
-- 3. 注释（供排障与 DBA 阅读）
-- ---------------------------------------------------------------------------
COMMENT ON COLUMN orgauth_authz.authz_decision_log.spi_used
    IS '本次判定参与的 L2 扩展点清单（JSON 数组，元素：spi=扩展点名 / impl=实现类标识 / ms=耗时毫秒 / degraded=是否降级 / reason=降级原因）。NULL=没有任何扩展点参与（未注册实现）。只记事实、不记决定；判定结果不依赖本列';
