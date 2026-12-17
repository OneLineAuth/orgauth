-- =============================================================================
-- V42 · 配额：配额（契约 §5.4，v2.6）
--
-- 三张表，**都不做双时态**：
--   quota_policy  —— 配置（limit_amount、window_kind）
--   quota_bucket  —— 计数器（used），键 + window_start
--   quota_consume —— 扣减流水（request_id 幂等 + 审计）
--
-- 两条设计决定，写在这里免得下一个人猜：
--   ① tool_name 用 ''（空串）表示"按动作汇总"，**不用 NULL**：
--      PostgreSQL 的唯一索引把 NULL 视为互不相等，用 NULL 会导致同一个"汇总桶"被建出无数行。
--   ② 计数器不做双时态：每次扣减写成新版本会让表按调用量爆炸，而历史版本没有查询价值
--      （"当时用了多少"看 quota_consume 流水）。这一点与全仓其它表的风格不同，
--      理由是计数器是"当下事实"，不是"历史事实"。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

SET lock_timeout = '3s';

-- -----------------------------------------------------------------------------
-- ① 配额配置
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.quota_policy (
    quota_policy_id VARCHAR(32)  NOT NULL,
    tenant_id       VARCHAR(32)  NOT NULL,
    principal       VARCHAR(32)  NULL,          -- NULL = 不限主体（按动作汇总的默认规则）
    action_code     VARCHAR(128) NOT NULL,
    tool_name       VARCHAR(64)  NOT NULL DEFAULT '',
    window_kind     VARCHAR(16)  NOT NULL,
    limit_amount    BIGINT       NOT NULL,
    is_active       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_by      VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_quota_policy PRIMARY KEY (quota_policy_id),
    CONSTRAINT fk_quota_policy_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_quota_policy_window CHECK (window_kind IN ('DAY', 'MONTH')),
    -- 0 是合法上限（等于"完全不允许"），负数不是
    CONSTRAINT ck_quota_policy_limit CHECK (limit_amount >= 0)
);

-- 同一租户下，同一 (principal, action, tool, window) 只允许一条生效配置。
-- principal 也用 '' 表示"不限主体"，避免 NULL 在唯一索引里的重复问题。
CREATE UNIQUE INDEX IF NOT EXISTS uk_quota_policy_key
    ON orgauth_authz.quota_policy
       (tenant_id, COALESCE(principal, ''), action_code, tool_name, window_kind)
    WHERE is_active;

COMMENT ON TABLE orgauth_authz.quota_policy
    IS '配额：配额配置。修改只影响后续窗口（bucket 建桶时复制 limit_amount）';
COMMENT ON COLUMN orgauth_authz.quota_policy.principal
    IS '主体：agent_id 优先，否则 subject.party_id；NULL=不限主体（默认规则）';
COMMENT ON COLUMN orgauth_authz.quota_policy.tool_name
    IS '工具名；空串=按动作汇总（不用 NULL，避免唯一索引把 NULL 当互不相等）';
COMMENT ON COLUMN orgauth_authz.quota_policy.window_kind
    IS '窗口：DAY/MONTH，均为 UTC calendar 窗口（契约 §5.4.1 写死 calendar，不支持 rolling）';
COMMENT ON COLUMN orgauth_authz.quota_policy.limit_amount
    IS '窗口内允许次数；0 表示完全不允许（合法配置）';

-- -----------------------------------------------------------------------------
-- ② 计数器
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.quota_bucket (
    tenant_id    VARCHAR(32)  NOT NULL,
    principal    VARCHAR(32)  NOT NULL,
    action_code  VARCHAR(128) NOT NULL,
    tool_name    VARCHAR(64)  NOT NULL DEFAULT '',
    window_kind  VARCHAR(16)  NOT NULL,
    window_start TIMESTAMPTZ  NOT NULL,
    used         BIGINT       NOT NULL DEFAULT 0,
    limit_amount BIGINT       NOT NULL,          -- 建桶时从 policy 复制，本窗口内不随 policy 变动
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT fk_quota_bucket_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_quota_bucket_window CHECK (window_kind IN ('DAY', 'MONTH')),
    CONSTRAINT ck_quota_bucket_used CHECK (used >= 0),
    CONSTRAINT ck_quota_bucket_start CHECK (
        -- window_start 必须是 UTC 整点日/月边界（契约 §5.4.4 硬规则 2）
        (window_kind = 'DAY'   AND window_start = date_trunc('day',   window_start)) OR
        (window_kind = 'MONTH' AND window_start = date_trunc('month', window_start))
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_quota_bucket
    ON orgauth_authz.quota_bucket
       (tenant_id, principal, action_code, tool_name, window_kind, window_start);

COMMENT ON TABLE orgauth_authz.quota_bucket
    IS '配额：配额计数器（当下事实，不做双时态）。扣减必须用 UPDATE ... WHERE used < limit_amount 原子完成';

-- -----------------------------------------------------------------------------
-- ③ 扣减流水（幂等 + 审计）
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.quota_consume (
    tenant_id        VARCHAR(32)  NOT NULL,
    request_id       VARCHAR(64)  NOT NULL,
    principal        VARCHAR(32)  NOT NULL,
    action_code      VARCHAR(128) NOT NULL,
    tool_name        VARCHAR(64)  NOT NULL DEFAULT '',
    window_kind      VARCHAR(16)  NOT NULL,
    window_start     TIMESTAMPTZ  NOT NULL,
    amount           BIGINT       NOT NULL,
    used_after       BIGINT       NOT NULL,
    remaining_after  BIGINT       NOT NULL,
    consumed_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_quota_consume PRIMARY KEY (tenant_id, request_id),
    CONSTRAINT fk_quota_consume_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_quota_consume_amount CHECK (amount > 0)
);

COMMENT ON TABLE orgauth_authz.quota_consume
    IS '配额：扣减流水。主键 (tenant_id, request_id) 承担幂等；重试返回这里的 used_after/remaining_after（首次结果，不重算）';
COMMENT ON COLUMN orgauth_authz.quota_consume.request_id
    IS '调用方生成的幂等键；同一逻辑调用重试必须复用';
COMMENT ON COLUMN orgauth_authz.quota_consume.used_after
    IS '首次扣减后的 used；重复提交直接回读，保证"越重试越少"不会发生';

-- 流水保留 30 天（契约 §5.4.6 幂等三条之 3：**不能按配额窗口清理**，
-- 否则 12/31 的扣减在 1/1 的重试会再扣一次）。清理由运维任务执行，本迁移不建定时任务。
CREATE INDEX IF NOT EXISTS idx_quota_consume_window
    ON orgauth_authz.quota_consume (tenant_id, consumed_at);

-- -----------------------------------------------------------------------------
-- ④ RLS + 最小授权（不授 DELETE/TRUNCATE）
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.quota_policy  ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.quota_policy  FORCE  ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.quota_bucket  ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.quota_bucket  FORCE  ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.quota_consume ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.quota_consume FORCE  ROW LEVEL SECURITY;

DROP POLICY IF EXISTS p_quota_policy_tenant  ON orgauth_authz.quota_policy;
DROP POLICY IF EXISTS p_quota_bucket_tenant  ON orgauth_authz.quota_bucket;
DROP POLICY IF EXISTS p_quota_consume_tenant ON orgauth_authz.quota_consume;

CREATE POLICY p_quota_policy_tenant ON orgauth_authz.quota_policy
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));
CREATE POLICY p_quota_bucket_tenant ON orgauth_authz.quota_bucket
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));
CREATE POLICY p_quota_consume_tenant ON orgauth_authz.quota_consume
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.quota_policy  TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.quota_bucket  TO orgauth_app;
GRANT SELECT, INSERT         ON orgauth_authz.quota_consume TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.quota_policy  TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.quota_bucket  TO orgauth_migrator;
GRANT SELECT, INSERT         ON orgauth_authz.quota_consume TO orgauth_migrator;
GRANT SELECT                 ON orgauth_authz.quota_policy  TO orgauth_audit;
GRANT SELECT                 ON orgauth_authz.quota_bucket  TO orgauth_audit;
GRANT SELECT                 ON orgauth_authz.quota_consume TO orgauth_audit;

-- -----------------------------------------------------------------------------
-- ⑤ 自检
-- -----------------------------------------------------------------------------
DO $do$
DECLARE v_cnt integer;
BEGIN
    SELECT count(*) INTO v_cnt
      FROM information_schema.tables
     WHERE table_schema = 'orgauth_authz'
       AND table_name IN ('quota_policy', 'quota_bucket', 'quota_consume');
    IF v_cnt <> 3 THEN
        RAISE EXCEPTION 'V42 自检失败：配额三表不全（期望 3，实际 %）', v_cnt;
    END IF;

    SELECT count(*) INTO v_cnt
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_authz'
       AND c.relname IN ('quota_policy', 'quota_bucket', 'quota_consume')
       AND c.relrowsecurity AND c.relforcerowsecurity;
    IF v_cnt <> 3 THEN
        RAISE EXCEPTION 'V42 自检失败：三张表的 RLS 未全部 ENABLE+FORCE（实际 %）', v_cnt;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_indexes
                    WHERE schemaname = 'orgauth_authz' AND indexname = 'uk_quota_bucket') THEN
        RAISE EXCEPTION 'V42 自检失败：uk_quota_bucket 缺失（并发扣减依赖它）';
    END IF;

    IF has_table_privilege('orgauth_app', 'orgauth_authz.quota_bucket', 'DELETE')
       OR has_table_privilege('orgauth_app', 'orgauth_authz.quota_consume', 'DELETE') THEN
        RAISE EXCEPTION 'V42 自检失败：orgauth_app 不应拥有配额表的 DELETE';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint k
                    WHERE k.conname = 'ck_quota_bucket_start'
                      AND k.conrelid = 'orgauth_authz.quota_bucket'::regclass) THEN
        RAISE EXCEPTION 'V42 自检失败：ck_quota_bucket_start 缺失（window_start 必须是整点边界）';
    END IF;
END
$do$;
