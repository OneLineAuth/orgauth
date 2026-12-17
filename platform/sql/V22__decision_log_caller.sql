-- =============================================================================
-- V22 · 判定日志补"调用方"与"判定时点/路径"字段
--
-- 依据：DDL 变更单 TS-DDL-2026-001（W1-2 会议通过，产品负责人已签）
-- 目的：
--   ① 北极星指标——生产周均判定量，按 client_id 去重、剔除沙箱（SANDBOX）
--   ② 历史判定排障——当时走的哪条时间轴（FAST / TEMPORAL）
--   ③ 权限体检——按 action_code 聚合，避免 JSONB 解析
--
-- 设计约束（评审已确认）：
--   · 只加可空列，不改任何现有列的类型与语义（只增不改）
--   · run-all.ps1 可能重复执行，本文件必须幂等
--   · PG 的 ADD CONSTRAINT 不支持 IF NOT EXISTS，必须用 DO 块判存在
--   · VALIDATE CONSTRAINT 不放在本文件：存量行该列全为 NULL，校验无收益，
--     却要逐分区扫表并持 SHARE UPDATE EXCLUSIVE（见变更单 §1.2）
--   · 回滚不删列，只回退代码（W1-2 改判，见变更单 §3）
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
    ADD COLUMN IF NOT EXISTS client_id     VARCHAR(64)  NULL,
    ADD COLUMN IF NOT EXISTS decision_path VARCHAR(16)  NULL,
    ADD COLUMN IF NOT EXISTS as_of         TIMESTAMPTZ  NULL,
    ADD COLUMN IF NOT EXISTS as_known_at   TIMESTAMPTZ  NULL,
    ADD COLUMN IF NOT EXISTS action_code   VARCHAR(128) NULL;

RESET lock_timeout;

-- ---------------------------------------------------------------------------
-- 2. 枚举约束（NOT VALID，幂等）
--    不加 VALIDATE：等待上线后的空闲窗口单独执行。
-- ---------------------------------------------------------------------------
DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_adl_decision_path'
          AND conrelid = 'orgauth_authz.authz_decision_log'::regclass
    ) THEN
        ALTER TABLE orgauth_authz.authz_decision_log
            ADD CONSTRAINT ck_adl_decision_path
            CHECK (decision_path IS NULL OR decision_path IN ('FAST', 'TEMPORAL'))
            NOT VALID;
    END IF;
END
$do$;

-- ---------------------------------------------------------------------------
-- 3. 北极星统计索引
--    注意：本索引服务"按租户/调用方查判定"，不服务 date_trunc('week', created_at)
--    这类周聚合（聚合靠分区裁剪 + 顺序扫）。别拿周聚合 SQL 验证索引收益。
--    生产库若已积累多月数据，改用 Runbook 的三段式（ON ONLY + 逐分区 CONCURRENTLY
--    + ATTACH），不得在本文件里硬编码分区名。
-- ---------------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS idx_adl_client_time
    ON orgauth_authz.authz_decision_log (tenant_id, client_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- 4. 注释（供排障与 DBA 阅读）
-- ---------------------------------------------------------------------------
COMMENT ON COLUMN orgauth_authz.authz_decision_log.client_id
    IS '调用方标识。三态互斥：NULL=未登记调用方（历史行/未配 Key）；SANDBOX=控制台沙箱；其他=凭据名。与 created_by（写入服务名）语义不同';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.decision_path
    IS '判定路径：FAST-当前态快照 / TEMPORAL-时态回源。新增取值须走 DDL 变更单（CHECK 枚举）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.as_of
    IS '本次判定实际使用的业务时点（含缺省填充后的值；以本列为准，request_payload 仅存原文）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.as_known_at
    IS '本次判定实际使用的系统认知时点（同上，以本列为准）';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.action_code
    IS '本次判定的 action（镜像请求体 action；命名对齐 permission_code 并避开 PG 关键字）';
