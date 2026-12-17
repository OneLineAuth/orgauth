-- =============================================================================
-- V14 · 变更执行日志（G-18 详情/执行日志）
--
-- 为什么需要：
--   org_change_event 只有"当前状态 + 几个时间戳"，回答不了"经历过哪几步、
--   失败在哪一步"。详情页要展示执行过程，必须有追加写的日志表。
--
-- 为什么只追加、不更新不删除：
--   执行日志是审计证据；可更新 = 不可信。失败日志用独立事务写，
--   业务事务回滚时失败原因仍然保留（见 ChangeExecutionLogWriter）。
--
-- 契约：platform/docs/契约/变更详情与执行日志_契约_v1.0.md
-- =============================================================================

CREATE TABLE IF NOT EXISTS orgauth_org.org_change_execution_log (
    log_id      VARCHAR(32)  NOT NULL,
    tenant_id   VARCHAR(32)  NOT NULL,
    change_id   VARCHAR(32)  NOT NULL,
    step        VARCHAR(32)  NOT NULL,
    level       VARCHAR(16)  NOT NULL DEFAULT 'INFO',
    message     VARCHAR(500) NULL,
    detail      JSONB        NULL,
    actor_id    VARCHAR(32)  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_org_change_execution_log PRIMARY KEY (log_id),
    CONSTRAINT fk_ocel_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT fk_ocel_change FOREIGN KEY (change_id)
        REFERENCES orgauth_org.org_change_event (change_id),
    CONSTRAINT ck_ocel_level CHECK (level IN ('INFO', 'WARN', 'ERROR'))
);

CREATE INDEX IF NOT EXISTS idx_ocel_change_time
    ON orgauth_org.org_change_execution_log (tenant_id, change_id, created_at);

COMMENT ON TABLE orgauth_org.org_change_execution_log
    IS '变更执行日志（V14）：只追加不更新；失败步骤用独立事务写，业务回滚后仍保留';
COMMENT ON COLUMN orgauth_org.org_change_execution_log.step
    IS '步骤编码：SUBMITTED/EXECUTING/PRECHECK_PASSED/DATA_CHANGED/EFFECTIVE/MATERIALIZED/FAILED/SPLIT_CLAIMED/SPLIT_RELEASED/ROLLBACK_CREATED';
COMMENT ON COLUMN orgauth_org.org_change_execution_log.detail
    IS '步骤上下文 JSON（不存 PII；异常消息截断）';

-- 与其它业务表一致：FORCE RLS + 租户策略；应用角色只读/只插
ALTER TABLE orgauth_org.org_change_execution_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_change_execution_log FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_ocel_tenant ON orgauth_org.org_change_execution_log;
CREATE POLICY p_ocel_tenant ON orgauth_org.org_change_execution_log
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT ON orgauth_org.org_change_execution_log TO orgauth_app;
-- 本地 profile 用 orgauth_migrator 连接（见 application-local.yml），必须同样授权，
-- 否则详情接口会报"对表 org_change_execution_log 权限不足"。
GRANT SELECT, INSERT ON orgauth_org.org_change_execution_log TO orgauth_migrator;
-- 不授 UPDATE/DELETE：日志只追加
