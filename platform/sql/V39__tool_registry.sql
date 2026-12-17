-- =============================================================================
-- V39 · 参数约束：工具注册表 + 参数约束
--
-- 只增不改；幂等（run-all.ps1 可重复执行）。
--
-- 变更：
--   ① 新表 orgauth_authz.tool_registry（工具元数据：归属系统 / 风险级别 / 参数骨架）
--   ② 新表 orgauth_authz.param_constraint（参数约束，挂 scope_policy）
--   ③ 两表 RLS（ENABLE + FORCE）+ 最小授权（不授 DELETE/TRUNCATE）
--   ④ 自检（只断言结构，不改数据）
--
-- ⚠️ 本迁移让"业务表总数 58 → 60、RLS 54 → 56"——
--    checks/verify.sql 的 ②/⑧ 期望值已同步修改；漏改的表现是 run-all.ps1 的 verify 段直接 FAIL。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ① 工具注册表
--
-- 为什么要有这张表（而不是继续只用 resource_type='tool'）：
--   resource_type 回答"这个动作属于哪类资源"，它不承载"这个工具归哪个系统、
--   风险多高、参数骨架长什么样"。审批能力 的审批中断要按 risk_level 决定"是否必须人工批"，
--   到时候再建表就得同时改判定链路。
--
-- risk_level 为什么先不建 CHECK：
--   值域（LOW/MEDIUM/HIGH 是否还要 CRITICAL）产品侧未定稿；写死 CHECK 后每加一档都要再来一次迁移。
--   判定侧本期**不消费** risk_level，所以"多一个未识别的值"不会影响任何结论。
--   一旦审批能力 开始消费它，必须同时补 CHECK（或改成引用表）。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.tool_registry (
    tool_id      VARCHAR(64) NOT NULL,
    tenant_id    VARCHAR(32) NOT NULL,
    tool_name    VARCHAR(64) NOT NULL,
    system_name  VARCHAR(64) NOT NULL,
    risk_level   VARCHAR(16) NOT NULL,
    param_schema JSONB       NOT NULL DEFAULT '{}'::jsonb,
    is_active    BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_tool_registry PRIMARY KEY (tool_id),
    CONSTRAINT fk_tool_registry_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    CONSTRAINT ck_tool_registry_schema_object CHECK (jsonb_typeof(param_schema) = 'object'),
    CONSTRAINT ck_tool_registry_name_not_blank CHECK (btrim(tool_name) <> '')
);

-- 判定/管理端都按 (tenant, tool_name) 找；不建唯一约束：同一 tool_name 在不同系统下
-- 是否允许重名尚未定稿，先不做"猜出来的"唯一性约束。
CREATE INDEX IF NOT EXISTS idx_tool_registry_name
    ON orgauth_authz.tool_registry (tenant_id, tool_name);

COMMENT ON TABLE orgauth_authz.tool_registry
    IS '参数约束：工具注册表（工具元数据）。判定不消费 risk_level（审批能力 审批用）；param_schema 只做文档与校验提示，不参与判定';
COMMENT ON COLUMN orgauth_authz.tool_registry.tool_id      IS '工具ID（主键）';
COMMENT ON COLUMN orgauth_authz.tool_registry.tenant_id    IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.tool_registry.tool_name    IS '工具名（对应 action 前缀，如 db / mail / repo）';
COMMENT ON COLUMN orgauth_authz.tool_registry.system_name  IS '归属系统（排障与分组用）';
COMMENT ON COLUMN orgauth_authz.tool_registry.risk_level   IS '风险级别（LOW/MEDIUM/HIGH，值域未定稿故不加 CHECK；判定侧不消费）';
COMMENT ON COLUMN orgauth_authz.tool_registry.param_schema IS '参数骨架 JSONB（文档用；不参与判定）';
COMMENT ON COLUMN orgauth_authz.tool_registry.is_active    IS '是否启用：停用用 FALSE，不物理删除';
COMMENT ON COLUMN orgauth_authz.tool_registry.created_at   IS '创建时间';

-- -----------------------------------------------------------------------------
-- ② 参数约束表（挂 scope_policy）
--
-- 为什么独立成表而不是塞进 scope_policy.scope_rule_value：
--   那一列已经承载"范围规则参数"（ORG_TREE 的 org_unit_id、COLLECTION 的 collection_id）。
--   再塞约束会让同一列有两种含义：排查时看到一段 JSON 得先判断"这是范围还是约束"。
--   独立表还能单独加索引、单独授权、单独审计。
--
-- 为什么不给 op 建 CHECK：
--   第一版只支持 EQ/IN/PREFIX，但"库里存在未知 op"必须由判定侧 fail-closed 处理
--   （视为不可满足），而不是让 INSERT 先失败——后者会把"历史数据/别的系统写入"变成
--   一次迁移失败，而不是一次可解释的拒绝。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.param_constraint (
    constraint_id    VARCHAR(64) NOT NULL,
    tenant_id        VARCHAR(32) NOT NULL,
    policy_id        VARCHAR(32) NOT NULL,
    param_name       VARCHAR(64) NOT NULL,
    op               VARCHAR(16) NOT NULL,
    value_json       JSONB       NOT NULL,
    valid_from       TIMESTAMPTZ NOT NULL,
    valid_to         TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    transaction_from TIMESTAMPTZ NOT NULL DEFAULT now(),
    transaction_to   TIMESTAMPTZ NOT NULL DEFAULT 'infinity'::timestamptz,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_param_constraint PRIMARY KEY (constraint_id),
    CONSTRAINT fk_param_constraint_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id),
    -- policy_id 与 scope_policy.policy_id 同宽（32）：长度不同的 varchar 建 FK 虽然能过，
    -- 但会让"ID 超长"在别的表上失败、在这张表上成功，埋下难以发现的类型漂移。
    CONSTRAINT fk_param_constraint_policy FOREIGN KEY (policy_id)
        REFERENCES orgauth_authz.scope_policy (policy_id),
    CONSTRAINT ck_param_constraint_valid_range CHECK (valid_from < valid_to),
    CONSTRAINT ck_param_constraint_tx_range CHECK (transaction_from < transaction_to),
    CONSTRAINT ck_param_constraint_param_not_blank CHECK (btrim(param_name) <> '')
);

CREATE INDEX IF NOT EXISTS idx_param_constraint_policy
    ON orgauth_authz.param_constraint (tenant_id, policy_id);

COMMENT ON TABLE orgauth_authz.param_constraint
    IS '参数约束：工具参数约束（挂在 scope_policy 上）。同一 policy 同一 param 多条规则由判定侧按求交表两两求交，禁止“最后一条生效”';
COMMENT ON COLUMN orgauth_authz.param_constraint.constraint_id    IS '约束ID（主键）';
COMMENT ON COLUMN orgauth_authz.param_constraint.tenant_id        IS '租户ID（多租户隔离字段）';
COMMENT ON COLUMN orgauth_authz.param_constraint.policy_id        IS '所属范围策略ID（FK → scope_policy.policy_id）';
COMMENT ON COLUMN orgauth_authz.param_constraint.param_name       IS '工具参数名（与 tool_registry.param_schema 的键同名）';
COMMENT ON COLUMN orgauth_authz.param_constraint.op              IS '约束算子：第一版只支持 EQ / IN / PREFIX；其它值由判定侧 fail-closed 视为不可满足（故不加 CHECK）';
COMMENT ON COLUMN orgauth_authz.param_constraint.value_json      IS '约束值 JSONB：EQ/PREFIX 为字符串，IN 为字符串数组';
COMMENT ON COLUMN orgauth_authz.param_constraint.valid_from      IS '业务生效时间（闭开区间起点）';
COMMENT ON COLUMN orgauth_authz.param_constraint.valid_to        IS '业务失效时间（infinity 表示至今）';
COMMENT ON COLUMN orgauth_authz.param_constraint.transaction_from IS '系统记录时间起（认知轴）';
COMMENT ON COLUMN orgauth_authz.param_constraint.transaction_to   IS '系统记录时间止（infinity 表示当前认知行）';
COMMENT ON COLUMN orgauth_authz.param_constraint.created_at      IS '创建时间';

-- -----------------------------------------------------------------------------
-- ③ RLS + 授权（最小权限：app/migrator 读写，audit 只读，不授 DELETE/TRUNCATE）
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.tool_registry ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.tool_registry FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_tool_registry_tenant ON orgauth_authz.tool_registry;
CREATE POLICY p_tool_registry_tenant ON orgauth_authz.tool_registry
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.param_constraint ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.param_constraint FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_param_constraint_tenant ON orgauth_authz.param_constraint;
CREATE POLICY p_param_constraint_tenant ON orgauth_authz.param_constraint
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.tool_registry    TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.tool_registry    TO orgauth_migrator;
GRANT SELECT                 ON orgauth_authz.tool_registry    TO orgauth_audit;

GRANT SELECT, INSERT, UPDATE ON orgauth_authz.param_constraint TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.param_constraint TO orgauth_migrator;
GRANT SELECT                 ON orgauth_authz.param_constraint TO orgauth_audit;

-- -----------------------------------------------------------------------------
-- ④ 自检（只断言结构，不改数据）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE v_ok boolean; v_cnt integer;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.tables
                    WHERE table_schema = 'orgauth_authz' AND table_name = 'tool_registry') THEN
        RAISE EXCEPTION 'V39 自检失败：tool_registry 表不存在';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.tables
                    WHERE table_schema = 'orgauth_authz' AND table_name = 'param_constraint') THEN
        RAISE EXCEPTION 'V39 自检失败：param_constraint 表不存在';
    END IF;

    SELECT count(*) INTO v_cnt FROM (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'orgauth_authz'
           AND c.relname IN ('tool_registry','param_constraint')
           AND c.relrowsecurity AND c.relforcerowsecurity
    ) x;
    IF v_cnt <> 2 THEN
        RAISE EXCEPTION 'V39 自检失败：两张新表的 RLS 未同时 ENABLE+FORCE（实际 %）', v_cnt;
    END IF;

    -- 约束必须挂在 scope_policy 上（不能变成“游离配置”）
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'fk_param_constraint_policy'
                      AND conrelid = 'orgauth_authz.param_constraint'::regclass) THEN
        RAISE EXCEPTION 'V39 自检失败：param_constraint 缺少指向 scope_policy 的外键';
    END IF;

    IF has_table_privilege('orgauth_app', 'orgauth_authz.param_constraint', 'DELETE')
       OR has_table_privilege('orgauth_app', 'orgauth_authz.param_constraint', 'TRUNCATE')
       OR has_table_privilege('orgauth_app', 'orgauth_authz.tool_registry', 'DELETE')
       OR has_table_privilege('orgauth_app', 'orgauth_authz.tool_registry', 'TRUNCATE') THEN
        RAISE EXCEPTION 'V39 自检失败：orgauth_app 不应拥有新表的 DELETE/TRUNCATE';
    END IF;
END
$do$;
