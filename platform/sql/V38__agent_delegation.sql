-- =============================================================================
-- V38 · Agent 与委托：Agent 主体 + 委托链（数据模型 + 决策日志可解释列）
--
-- 只增不改；幂等（run-all.ps1 可重复执行）。
--
-- 变更：
--   ① 新表 orgauth_authz.agent_delegation（委托关系；双时态 + 状态）
--   ② 放开 orgauth_core.party.party_type 的 CHECK，允许 AGENT / SERVICE
--   ③ authz_decision_log 增加 agent_id / on_behalf_of / delegation_id
--   ④ 新表 RLS（ENABLE + FORCE）+ 双角色授权（不授 DELETE/TRUNCATE）
--   ⑤ 自检（只断言结构，不改数据）
--
-- ⚠️ 本迁移会让"业务表总数 57 → 58、RLS 53 → 54"，
--    所以 checks/verify.sql 的 ②/⑧ 两条期望值已同步修改。漏改的表现是
--    run-all.ps1 的 verify 段直接 FAIL（那正是这两条断言存在的意义）。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ① 委托关系表
--
-- 为什么不是"把人变成 Agent"而是单独一张表：
--   Agent 是"谁在操作"，委托是"它凭什么代表谁"。同一对 (agent, on_behalf_of)
--   随时间可能有多条（换岗、换授权人、续期），所以必须是带双时态的**关系**，
--   而不是 party 上的一个字段——否则"当时那条委托是否存在"无法回放。
--
-- 为什么 status 不写 CHECK 枚举：
--   值域（ACTIVE / 是否还要 SUSPENDED、REVOKED）产品侧尚未定稿。写死 CHECK 后
--   每加一个值都要再来一次 V39；判定侧的做法是 status='ACTIVE' 才采信（fail-closed），
--   其它值一律视为"没有生效的委托"，与"多一个枚举值"的后果一致。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.agent_delegation (
    delegation_id        VARCHAR(32)  NOT NULL,
    tenant_id            VARCHAR(32)  NOT NULL,
    agent_id             VARCHAR(32)  NOT NULL,
    on_behalf_of         VARCHAR(32)  NOT NULL,
    acting_assignment_id VARCHAR(32)  NULL,
    granted_by           VARCHAR(32)  NOT NULL,
    reason               VARCHAR(200) NULL,
    valid_from           TIMESTAMPTZ  NOT NULL,
    valid_to             TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    transaction_to       TIMESTAMPTZ  NOT NULL DEFAULT 'infinity'::timestamptz,
    status               VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_agent_delegation PRIMARY KEY (delegation_id),
    CONSTRAINT fk_agent_delegation_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_agent_delegation_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_agent_delegation_tx_range CHECK (transaction_from < transaction_to)
);

-- 判定主查询的谓词：tenant + agent + on_behalf_of（+ 时点），见 AgentDelegationMapper
CREATE INDEX IF NOT EXISTS idx_agent_delegation_lookup
    ON orgauth_authz.agent_delegation (tenant_id, agent_id, on_behalf_of);

COMMENT ON TABLE orgauth_authz.agent_delegation
    IS 'Agent 与委托：Agent 委托关系（Agent 代表某 party 行事的授权凭证）。判定侧只采信 status=ACTIVE 且在 as_of 有效的行；多条同时有效且无法区分时 400 AMBIGUOUS_DELEGATION';
COMMENT ON COLUMN orgauth_authz.agent_delegation.delegation_id        IS '委托ID（雪花ID转字符串，主键）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.tenant_id            IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.agent_id             IS 'Agent 主体ID（orgauth_core.party.party_id，party_type=AGENT）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.on_behalf_of         IS '被代表的 party_id（委托人的权限参与"取交集"，绝不放大）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.acting_assignment_id IS '代表哪条任职（可空；空=按 as_of 解析委托人唯一有效任职，0 条或 ≥2 条一律 fail-closed）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.granted_by           IS '谁授的权（审计用；不参与判定）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.reason               IS '授权理由（可空；审计用）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.valid_from           IS '委托生效时间（闭开区间起点）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.valid_to             IS '委托失效时间（infinity 表示至今）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.transaction_from     IS '系统记录时间起（认知轴）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.transaction_to       IS '系统记录时间止（infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.status               IS '委托状态：只采信 ACTIVE；其它值一律视为无有效委托（fail-closed，值域未定故不加 CHECK）';
COMMENT ON COLUMN orgauth_authz.agent_delegation.created_at           IS '创建时间';

-- -----------------------------------------------------------------------------
-- ② party_type 放开 AGENT / SERVICE
--    现状（V2）：CHECK (party_type IN ('PERSON','EXTERNAL'))
--    用 NOT VALID + VALIDATE：避免 ADD CONSTRAINT 期间的整表校验锁（同 V35 ①）
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_core.party DROP CONSTRAINT IF EXISTS ck_party_type;
ALTER TABLE orgauth_core.party
    ADD CONSTRAINT ck_party_type
    CHECK (party_type IN ('PERSON', 'EXTERNAL', 'AGENT', 'SERVICE')) NOT VALID;
ALTER TABLE orgauth_core.party VALIDATE CONSTRAINT ck_party_type;
RESET lock_timeout;

COMMENT ON COLUMN orgauth_core.party.party_type
    IS '主体类型枚举：PERSON-自然人 / EXTERNAL-外部用工 / AGENT-AI代理（v2.0 Agent 能力）/ SERVICE-服务账号（v2.0 Agent 能力）';

-- -----------------------------------------------------------------------------
-- ③ 决策日志补三列（可空；catalog-only；带等锁，同 V22/V31/V32/V35）
--    只在 Agent 场景写值，普通请求保持 NULL —— "没有 Agent"与"Agent 解析失败"必须可区分。
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_decision_log
    ADD COLUMN IF NOT EXISTS agent_id     VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS on_behalf_of VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS delegation_id VARCHAR(32) NULL;
RESET lock_timeout;

CREATE INDEX IF NOT EXISTS idx_adl_agent
    ON orgauth_authz.authz_decision_log (tenant_id, agent_id, created_at DESC)
    WHERE agent_id IS NOT NULL;

COMMENT ON COLUMN orgauth_authz.authz_decision_log.agent_id
    IS 'v2.0 Agent 能力：本次判定的 Agent 主体（普通请求为 NULL）；与 subject_context 一起回答"谁在操作"';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.on_behalf_of
    IS 'v2.0 Agent 能力：本次判定代表的 party（普通请求为 NULL）；用于回答"它代表谁"';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.delegation_id
    IS 'v2.0 Agent 能力：命中的委托行 ID（普通请求 / 委托解析失败时为 NULL）；判定复现的唯一回指键';

-- -----------------------------------------------------------------------------
-- ④ 新表 RLS + 授权（最小权限：app/migrator 读写，audit 只读，不授 DELETE/TRUNCATE）
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.agent_delegation ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.agent_delegation FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_agent_delegation_tenant ON orgauth_authz.agent_delegation;
CREATE POLICY p_agent_delegation_tenant ON orgauth_authz.agent_delegation
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.agent_delegation TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.agent_delegation TO orgauth_migrator;
GRANT SELECT                 ON orgauth_authz.agent_delegation TO orgauth_audit;

-- -----------------------------------------------------------------------------
-- ⑤ 自检（只断言结构，不改数据）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE v_ok boolean;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.tables
                    WHERE table_schema = 'orgauth_authz' AND table_name = 'agent_delegation') THEN
        RAISE EXCEPTION 'V38 自检失败：agent_delegation 表不存在';
    END IF;

    SELECT c.relrowsecurity AND c.relforcerowsecurity INTO v_ok
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_authz' AND c.relname = 'agent_delegation';
    IF v_ok IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'V38 自检失败：agent_delegation 的 RLS 未同时 ENABLE+FORCE';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_indexes
                    WHERE schemaname = 'orgauth_authz'
                      AND indexname  = 'idx_agent_delegation_lookup') THEN
        RAISE EXCEPTION 'V38 自检失败：idx_agent_delegation_lookup 缺失';
    END IF;

    SELECT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_party_type'
                      AND conrelid = 'orgauth_core.party'::regclass
                      AND pg_get_constraintdef(oid) LIKE '%AGENT%'
                      AND pg_get_constraintdef(oid) LIKE '%SERVICE%')
      INTO v_ok;
    IF NOT v_ok THEN
        RAISE EXCEPTION 'V38 自检失败：ck_party_type 未同时含 AGENT 与 SERVICE';
    END IF;

    IF (SELECT count(*) FROM information_schema.columns
         WHERE table_schema = 'orgauth_authz'
           AND table_name   = 'authz_decision_log'
           AND column_name IN ('agent_id','on_behalf_of','delegation_id')) <> 3 THEN
        RAISE EXCEPTION 'V38 自检失败：决策日志的 agent_id/on_behalf_of/delegation_id 三列不全';
    END IF;

    -- 新表不得被授 DELETE/TRUNCATE（D9 门禁，verify.sql ⑧b/⑧c 会再验一次）
    IF has_table_privilege('orgauth_app', 'orgauth_authz.agent_delegation', 'DELETE')
       OR has_table_privilege('orgauth_app', 'orgauth_authz.agent_delegation', 'TRUNCATE') THEN
        RAISE EXCEPTION 'V38 自检失败：orgauth_app 不应拥有 agent_delegation 的 DELETE/TRUNCATE';
    END IF;
END
$do$;
