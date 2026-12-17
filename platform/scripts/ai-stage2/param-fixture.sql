-- =============================================================================
-- 参数约束 · 验收 C（真库）夹具：工具注册表 + 参数约束
--
-- 前置：已跑过早期版本 / Agent 能力 夹具（同租户 T-ASOF-DEMO）：
--   platform/scripts/ai-stage0/fixture.sql      → 视图/目录/组织树/角色骨架
--   platform/scripts/ai-stage1/agent-fixture.sql → Agent P-AGENT1 + 委托人 P-ASOF2 + 委托 DLG-VALID
--
-- 本文件新增：
--   tool_registry    : mail.send（system=mail, risk=MEDIUM）
--   param_constraint : 两条 PREFIX 约束，分别挂在
--                      Agent 策略 SP-AGENT-ALL 与委托人策略 SP-ASOF2-DEPT1 上
--
-- 验收分两个状态（同一条 SQL 的两种写法，便于用一条 UPDATE 切换）：
--   状态 A（默认）：两侧都是 PREFIX "alice@"  → 用例 1 ALLOW
--   状态 B（切换）：把 Agent 侧改成 PREFIX "bob@" → 用例 3 CONFLICT
--   切换语句见文件末尾注释。
-- =============================================================================

\set ON_ERROR_STOP on

SET search_path = orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, public;
SET app.current_tenant = 'T-ASOF-DEMO';

-- ---------------------------------------------------------------------------
-- 0. 幂等清理
-- ---------------------------------------------------------------------------
DELETE FROM orgauth_authz.param_constraint WHERE tenant_id = 'T-ASOF-DEMO'
  AND constraint_id IN ('PC-AGENT-TO', 'PC-DELEGATOR-TO');
DELETE FROM orgauth_authz.tool_registry    WHERE tenant_id = 'T-ASOF-DEMO'
  AND tool_id = 'TOOL-MAIL-SEND';
-- tool:call 的授权链（早期版本 的夹具只登了 asof_demo:read；判定是按 permission_code JOIN 的，
-- 没有这条角色绑定，任何 tool:call 都会是 NO_GRANT_IN_DIMENSION）
DELETE FROM orgauth_authz.role_permission WHERE tenant_id = 'T-ASOF-DEMO'
  AND role_permission_id IN ('RP-AGENT-TOOL', 'RP-DEPT1-TOOL');
DELETE FROM orgauth_authz.permission      WHERE tenant_id = 'T-ASOF-DEMO'
  AND permission_id = 'P-TOOL-CALL';
DELETE FROM orgauth_authz.resource_type   WHERE tenant_id = 'T-ASOF-DEMO'
  AND resource_type_id = 'RT-TOOL-DEMO';

-- ---------------------------------------------------------------------------
-- 0.1 目录：工具资源 + tool:call 权限 + 两个角色的绑定
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active,
     created_by, updated_by)
VALUES ('RT-TOOL-DEMO', 'T-ASOF-DEMO', 'tool', '工具', '["call"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active,
     created_by, updated_by)
VALUES ('P-TOOL-CALL', 'T-ASOF-DEMO', 'RT-TOOL-DEMO', 'tool:call', '工具-调用', TRUE,
        'SYSTEM', 'SYSTEM');

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES ('RP-AGENT-TOOL', 'T-ASOF-DEMO', 'R-AGENT-ADMIN', 'P-TOOL-CALL',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
       ('RP-DEPT1-TOOL', 'T-ASOF-DEMO', 'R-DEPT1', 'P-TOOL-CALL',
        '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity');

-- ---------------------------------------------------------------------------
-- 1. 工具注册表
--    risk_level 只是元数据（判定不消费）；param_schema 供文档/前端提示用。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.tool_registry
    (tool_id, tenant_id, tool_name, system_name, risk_level, param_schema, is_active)
VALUES ('TOOL-MAIL-SEND', 'T-ASOF-DEMO', 'mail.send', 'mail', 'MEDIUM',
        '{"to":"string","subject":"string"}'::jsonb, TRUE);

-- ---------------------------------------------------------------------------
-- 2. 参数约束（挂在Agent 能力 已建好的两条策略上）
--    注意：约束只对 tool:* 动作生效（契约 §5.1「适用」）。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.param_constraint
    (constraint_id, tenant_id, policy_id, param_name, op, value_json,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES
    ('PC-AGENT-TO', 'T-ASOF-DEMO', 'SP-AGENT-ALL', 'to', 'PREFIX', '"alice@"',
     '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity'),
    ('PC-DELEGATOR-TO', 'T-ASOF-DEMO', 'SP-ASOF2-DEPT1', 'to', 'PREFIX', '"alice@"',
     '2025-01-01T00:00:00Z', 'infinity', '2025-01-01T00:00:00Z', 'infinity');

RESET app.current_tenant;

-- 自检
SELECT 'tool_registry'   AS item, count(*)::text AS n FROM orgauth_authz.tool_registry
 WHERE tenant_id = 'T-ASOF-DEMO' AND tool_id = 'TOOL-MAIL-SEND'
UNION ALL
SELECT 'agent_constraint', count(*)::text FROM orgauth_authz.param_constraint
 WHERE tenant_id = 'T-ASOF-DEMO' AND constraint_id = 'PC-AGENT-TO'
UNION ALL
SELECT 'delegator_constraint', count(*)::text FROM orgauth_authz.param_constraint
 WHERE tenant_id = 'T-ASOF-DEMO' AND constraint_id = 'PC-DELEGATOR-TO';

-- =============================================================================
-- 状态切换（用例 3：约束冲突）
--   UPDATE orgauth_authz.param_constraint SET value_json = '"bob@"'
--    WHERE tenant_id = 'T-ASOF-DEMO' AND constraint_id = 'PC-AGENT-TO';
-- 恢复：
--   UPDATE orgauth_authz.param_constraint SET value_json = '"alice@"'
--    WHERE tenant_id = 'T-ASOF-DEMO' AND constraint_id = 'PC-AGENT-TO';
-- =============================================================================
