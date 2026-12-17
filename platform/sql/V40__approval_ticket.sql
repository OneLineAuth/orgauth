-- =============================================================================
-- V40 · 审批闸门：审批工单 + 决策日志支持 REQUIRE_APPROVAL
--
-- 契约依据：check契约_v2.0_设计.md §5.2（v2.3 增量）
--
-- 变更：
--   ① 新表 orgauth_authz.approval_ticket（工单；含幂等指纹与"仅 PENDING"的部分唯一索引）
--   ② authz_decision_log.decision 从 VARCHAR(8) 放宽到 VARCHAR(16)，
--      ck_adl_decision 增加 REQUIRE_APPROVAL（NOT VALID + VALIDATE）
--   ③ authz_decision_log 新增 approval_ticket_id 单列 + 部分索引
--   ④ 新表 RLS + 最小授权；自检
--
-- ⚠️ ② 是**必须**的：REQUIRE_APPROVAL 有 16 个字符，旧列宽 VARCHAR(8) 装不下；
--    不改的直接后果是"判定返回了新值 → 写决策日志失败"（而写日志失败不会改变判定，
--    只会让审计静默缺一段——恰恰是这类系统最不能接受的失败方式）。
-- ⚠️ 本迁移让业务表 60 → 61、RLS 56 → 57，verify.sql 已同步。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ① 审批工单
--
-- 为什么要有 request_fingerprint：
--   同一 (tenant, subject, action, resource, risk) 在未决期间重复 /check 必须复用同一张工单，
--   否则 Agent 的重试会刷出成百上千张垃圾工单，审批人永远追不上。
--   指纹由应用层对规范化字段做 SHA-256，库里只存哈希（不存明文组合，避免字段变更即索引失效）。
--
-- 为什么用"部分唯一索引"而不是应用层先查后插：
--   并发下"查不到 → 插入"必然出现两张 PENDING；唯一索引让第二张插入失败，
--   应用层随后读回第一张即可。靠先查后插只能靠运气。
--
-- 为什么 expires_at 必填：
--   没有过期的工单等于"一次审批永久有效"，与"临时授权"的语义相反。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.approval_ticket (
    ticket_id           VARCHAR(32)  NOT NULL,
    tenant_id           VARCHAR(32)  NOT NULL,
    request_fingerprint VARCHAR(64)  NOT NULL,
    subject_party_id    VARCHAR(32)  NOT NULL,
    agent_id            VARCHAR(32)  NULL,
    on_behalf_of        VARCHAR(32)  NULL,
    action_code         VARCHAR(128) NOT NULL,
    resource_type       VARCHAR(64)  NULL,
    resource_id         VARCHAR(64)  NULL,
    org_id              VARCHAR(32)  NULL,
    risk_level          VARCHAR(16)  NOT NULL,
    status              VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    requested_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at          TIMESTAMPTZ  NOT NULL,
    decided_by          VARCHAR(32)  NULL,
    decided_at          TIMESTAMPTZ  NULL,
    decision_reason     VARCHAR(200) NULL,

    CONSTRAINT pk_approval_ticket PRIMARY KEY (ticket_id),
    CONSTRAINT fk_approval_ticket_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_approval_ticket_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED')),
    CONSTRAINT ck_approval_ticket_expiry CHECK (expires_at > requested_at)
);

-- 幂等：同一租户 + 同一指纹，最多一张"未决"工单
CREATE UNIQUE INDEX IF NOT EXISTS uk_approval_ticket_pending
    ON orgauth_authz.approval_ticket (tenant_id, request_fingerprint)
    WHERE status = 'PENDING';

-- 审批人/运维按状态与到期时间捞单
CREATE INDEX IF NOT EXISTS idx_approval_ticket_status
    ON orgauth_authz.approval_ticket (tenant_id, status, expires_at);

COMMENT ON TABLE orgauth_authz.approval_ticket
    IS '审批闸门：审批工单。同一 (tenant, fingerprint) 未决期间复用；批准后必须由调用方重新 /check（工单本身不改判定表）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.ticket_id           IS '工单ID（主键）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.tenant_id           IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.request_fingerprint IS '请求指纹（tenant+subject+action+resource+risk 的规范化 SHA-256），用于未决期间幂等复用';
COMMENT ON COLUMN orgauth_authz.approval_ticket.subject_party_id    IS '发起判定的主体 party_id（Agent 场景下是 Agent 自己）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.agent_id            IS 'Agent 主体（普通请求为 NULL）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.on_behalf_of        IS '被代表的 party（普通请求为 NULL）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.action_code         IS '动作（如 tool:call）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.resource_type       IS '资源类型（如 tool）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.resource_id         IS '资源ID（如 mail.send）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.org_id              IS '资源所属组织（来自 context_attributes.org_id）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.risk_level          IS '触发审批的风险级别（第一版只消费 HIGH）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.status              IS '状态：PENDING / APPROVED / REJECTED / EXPIRED';
COMMENT ON COLUMN orgauth_authz.approval_ticket.requested_at        IS '建单时间';
COMMENT ON COLUMN orgauth_authz.approval_ticket.expires_at          IS '工单过期时间（必须晚于建单时间；过期后需重新 /check）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.decided_by          IS '审批人（未决为 NULL）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.decided_at          IS '审批时间（未决为 NULL）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.decision_reason     IS '审批意见（可空）';

-- -----------------------------------------------------------------------------
-- ② decision 列放宽 + CHECK 增加值
--    分开写：先改类型（catalog-only，但仍等锁），再换约束（NOT VALID → VALIDATE）。
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_decision_log
    ALTER COLUMN decision TYPE VARCHAR(16);
RESET lock_timeout;

SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_decision_log DROP CONSTRAINT IF EXISTS ck_adl_decision;
ALTER TABLE orgauth_authz.authz_decision_log
    ADD CONSTRAINT ck_adl_decision
    CHECK (decision IN ('ALLOW', 'DENY', 'REQUIRE_APPROVAL')) NOT VALID;
ALTER TABLE orgauth_authz.authz_decision_log VALIDATE CONSTRAINT ck_adl_decision;
RESET lock_timeout;

COMMENT ON COLUMN orgauth_authz.authz_decision_log.decision
    IS '判定结论：ALLOW / DENY / REQUIRE_APPROVAL（v2.3，非终局——批准后需重新 /check）';

-- -----------------------------------------------------------------------------
-- ③ approval_ticket_id 单列（审批侧要按工单号反查它影响过的所有判定）
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_decision_log
    ADD COLUMN IF NOT EXISTS approval_ticket_id VARCHAR(32) NULL;
RESET lock_timeout;

CREATE INDEX IF NOT EXISTS idx_adl_approval
    ON orgauth_authz.authz_decision_log (tenant_id, approval_ticket_id)
    WHERE approval_ticket_id IS NOT NULL;

COMMENT ON COLUMN orgauth_authz.authz_decision_log.approval_ticket_id
    IS '审批闸门：本次判定产生的审批工单（仅 REQUIRE_APPROVAL 非空）；用于按工单号反查判定';

-- -----------------------------------------------------------------------------
-- ④ 新表 RLS + 最小授权（不授 DELETE/TRUNCATE）
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.approval_ticket ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.approval_ticket FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_approval_ticket_tenant ON orgauth_authz.approval_ticket;
CREATE POLICY p_approval_ticket_tenant ON orgauth_authz.approval_ticket
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.approval_ticket TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.approval_ticket TO orgauth_migrator;
GRANT SELECT                 ON orgauth_authz.approval_ticket TO orgauth_audit;

-- -----------------------------------------------------------------------------
-- ⑤ 自检（只断言结构，不改数据）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE v_ok boolean;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.tables
                    WHERE table_schema = 'orgauth_authz' AND table_name = 'approval_ticket') THEN
        RAISE EXCEPTION 'V40 自检失败：approval_ticket 表不存在';
    END IF;

    SELECT c.relrowsecurity AND c.relforcerowsecurity INTO v_ok
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_authz' AND c.relname = 'approval_ticket';
    IF v_ok IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'V40 自检失败：approval_ticket 的 RLS 未同时 ENABLE+FORCE';
    END IF;

    -- decision 列必须装得下 16 个字符
    IF (SELECT character_maximum_length FROM information_schema.columns
         WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
           AND column_name = 'decision') < 16 THEN
        RAISE EXCEPTION 'V40 自检失败：authz_decision_log.decision 仍是窄列（装不下 REQUIRE_APPROVAL）';
    END IF;

    SELECT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_adl_decision'
                      AND conrelid = 'orgauth_authz.authz_decision_log'::regclass
                      AND pg_get_constraintdef(oid) LIKE '%REQUIRE_APPROVAL%'
                      AND convalidated)
      INTO v_ok;
    IF NOT v_ok THEN
        RAISE EXCEPTION 'V40 自检失败：ck_adl_decision 未含 REQUIRE_APPROVAL 或未 VALIDATE';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_indexes
                    WHERE schemaname = 'orgauth_authz'
                      AND indexname = 'uk_approval_ticket_pending') THEN
        RAISE EXCEPTION 'V40 自检失败：uk_approval_ticket_pending（幂等索引）缺失';
    END IF;

    IF has_table_privilege('orgauth_app', 'orgauth_authz.approval_ticket', 'DELETE')
       OR has_table_privilege('orgauth_app', 'orgauth_authz.approval_ticket', 'TRUNCATE') THEN
        RAISE EXCEPTION 'V40 自检失败：orgauth_app 不应拥有 approval_ticket 的 DELETE/TRUNCATE';
    END IF;
END
$do$;
