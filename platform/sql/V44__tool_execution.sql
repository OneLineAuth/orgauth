-- =============================================================================
-- V44 · 四步编排：工具执行台账
--
-- 契约依据：check契约_v2.0_设计.md §9.1（v2.7）
--
-- 为什么要这张表（契约 §9.1-三）：consume 的幂等只保证"额度不重复扣"，
--   不保证"副作用只发生一次"。同一 request_id 重放时若照旧执行，邮件会发两封。
--   所以调用方必须自己维护执行台账，按 (tenant_id, request_id) 判定是否已执行。
--
-- 键：主键就是幂等键 (tenant_id, request_id)，不另建唯一索引。
--
-- ⚠️ 时区（沿用 V42/V43 的教训）：created_at 的比较一律用 now()（UTC 语义），
--   不得用 date_trunc 之类依赖会话时区的函数——否则非 UTC 会话下超时判定会漂。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;
SET lock_timeout = '3s';

CREATE TABLE IF NOT EXISTS orgauth_authz.tool_execution (
    tenant_id         VARCHAR(32)  NOT NULL,
    request_id        VARCHAR(128) NOT NULL,
    tool_name         VARCHAR(64)  NOT NULL,
    action_code       VARCHAR(64)  NOT NULL,
    principal         VARCHAR(64)  NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    decision          VARCHAR(16)  NOT NULL DEFAULT 'ALLOW',
    approval_ticket_id VARCHAR(32) NULL,
    quota_used_after  BIGINT       NULL,
    result_json       TEXT         NULL,
    result_omitted    BOOLEAN      NOT NULL DEFAULT FALSE,
    error_digest      VARCHAR(64)  NULL,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_tool_execution PRIMARY KEY (tenant_id, request_id),
    CONSTRAINT fk_tool_execution_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_tool_execution_status
        CHECK (status IN ('RESERVED', 'SUCCEEDED', 'FAILED')),
    -- 只有 ALLOW 才会落账（DENY / REQUIRE_APPROVAL 不落账，契约 §9.1 H3）
    CONSTRAINT ck_tool_execution_decision CHECK (decision = 'ALLOW'),
    -- 成功必须有结果，或者明确标记"结果被省略"（超 64 KB）
    CONSTRAINT ck_tool_execution_result
        CHECK (status <> 'SUCCEEDED' OR result_json IS NOT NULL OR result_omitted),
    -- 失败必须有摘要，便于人工核查（不存堆栈）
    CONSTRAINT ck_tool_execution_error
        CHECK (status <> 'FAILED' OR error_digest IS NOT NULL)
);

-- 超时扫描：捞"预占但未确认结果"的行（契约 §9.1：RESERVED 超时后报 IN_DOUBT，不自动重执）
CREATE INDEX IF NOT EXISTS idx_tool_execution_pending
    ON orgauth_authz.tool_execution (tenant_id, created_at)
    WHERE status = 'RESERVED';

COMMENT ON TABLE orgauth_authz.tool_execution
    IS '四步编排：工具执行台账。主键即幂等键；RESERVED 必须先于执行写入（契约 §9.1 H5）';
COMMENT ON COLUMN orgauth_authz.tool_execution.request_id
    IS '调用方生成的幂等键；重试必须复用（契约 §9.1 H2/H7），网关不得自己生成';
COMMENT ON COLUMN orgauth_authz.tool_execution.status
    IS 'RESERVED=已预占未确认（超时报 IN_DOUBT）/ SUCCEEDED=成功（重放不执行）/ FAILED=失败（需换新 request_id）';
COMMENT ON COLUMN orgauth_authz.tool_execution.result_json
    IS '成功结果，上限 64 KB；超限时置 result_omitted=true，重放只回 replayed=true';
COMMENT ON COLUMN orgauth_authz.tool_execution.error_digest
    IS '异常摘要（类名+消息哈希），不存堆栈';

-- RLS + 最小授权（不授 DELETE/TRUNCATE，与 V42 同形状）
ALTER TABLE orgauth_authz.tool_execution ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.tool_execution FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_tool_execution_tenant ON orgauth_authz.tool_execution;
CREATE POLICY p_tool_execution_tenant ON orgauth_authz.tool_execution
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.tool_execution TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.tool_execution TO orgauth_migrator;
GRANT SELECT                 ON orgauth_authz.tool_execution TO orgauth_audit;

-- 自检
DO $do$
DECLARE v_cnt integer;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.tables
                    WHERE table_schema = 'orgauth_authz' AND table_name = 'tool_execution') THEN
        RAISE EXCEPTION 'V44 自检失败：tool_execution 不存在';
    END IF;

    SELECT count(*) INTO v_cnt
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_authz' AND c.relname = 'tool_execution'
       AND c.relrowsecurity AND c.relforcerowsecurity;
    IF v_cnt <> 1 THEN
        RAISE EXCEPTION 'V44 自检失败：tool_execution 的 RLS 未同时 ENABLE+FORCE';
    END IF;

    SELECT count(*) INTO v_cnt
      FROM pg_constraint
     WHERE conrelid = 'orgauth_authz.tool_execution'::regclass
       AND conname IN ('pk_tool_execution', 'ck_tool_execution_status',
                       'ck_tool_execution_decision', 'ck_tool_execution_result',
                       'ck_tool_execution_error');
    IF v_cnt <> 5 THEN
        RAISE EXCEPTION 'V44 自检失败：约束不全（期望 5，实际 %）', v_cnt;
    END IF;

    IF has_table_privilege('orgauth_app', 'orgauth_authz.tool_execution', 'DELETE')
       OR has_table_privilege('orgauth_app', 'orgauth_authz.tool_execution', 'TRUNCATE') THEN
        RAISE EXCEPTION 'V44 自检失败：orgauth_app 不应拥有 tool_execution 的 DELETE/TRUNCATE';
    END IF;
END
$do$;
