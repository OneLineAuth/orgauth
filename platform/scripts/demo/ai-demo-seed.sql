-- =============================================================================
-- OrgAuth · AI 演练台演示数据（叠加在 demo-seed.sql 之上，租户 T-DEMO）
--
--   前置：先跑 platform/sql/demo/demo-seed.sql（组织树/人员/角色/快照都由它准备）
--   用法：
--     psql -v ON_ERROR_STOP=1 -f platform/sql/demo/demo-seed.sql
--     psql -v ON_ERROR_STOP=1 -f platform/scripts/demo/ai-demo-seed.sql
--
--   造出来的"一条可点通的故事"（对应沙箱演练台四步）：
--     ① 普通请求：张伟（P-ZHANGWEI，电厂A厂长）调 tool:call → ALLOW + 可见 OU-PLANTA 子树
--     ② Agent：AI 助手（P-AI-AGENT）代张伟声明 → 权限取【两人交集】，只会更严
--     ③ 高风险：mail.send 标 HIGH → REQUIRE_APPROVAL + 工单号
--     ④ 配额：Agent 每天 5 次 → consume 能看到 remaining 递减、重放不重复扣
--
--   为什么单独一个文件、不并进 demo-seed.sql：
--     AI 能力是"叠加层"，客户不用 AI 时不应该被迫接受这些表与角色。
--     两个文件各自幂等，可以只跑前者。
--
--   幂等：所有写入按固定 ID 先删后插；重复执行结果一致。
-- =============================================================================

SET app.current_tenant = 'T-DEMO';

-- -----------------------------------------------------------------------------
-- 0. 幂等清理（先子后父；只动本文件自己的 ID，绝不按租户整表删）
-- -----------------------------------------------------------------------------
DELETE FROM orgauth_authz.quota_consume
 WHERE tenant_id = 'T-DEMO' AND principal = 'P-AI-AGENT';
DELETE FROM orgauth_authz.quota_bucket
 WHERE tenant_id = 'T-DEMO' AND principal = 'P-AI-AGENT';
DELETE FROM orgauth_authz.quota_policy
 WHERE tenant_id = 'T-DEMO' AND quota_policy_id IN ('QP-AI-AGENT-DAY', 'QP-DEMO-MAIL-DAY');

DELETE FROM orgauth_authz.param_constraint
 WHERE tenant_id = 'T-DEMO' AND constraint_id = 'PC-AI-TO-ALICE';
DELETE FROM orgauth_authz.tool_registry
 WHERE tenant_id = 'T-DEMO' AND tool_id = 'TOOL-MAIL-SEND';

DELETE FROM orgauth_authz.agent_delegation
 WHERE tenant_id = 'T-DEMO' AND delegation_id = 'DLG-AI-DEMO';

DELETE FROM orgauth_authz.role_scope_policy
 WHERE tenant_id = 'T-DEMO' AND role_scope_policy_id = 'RSP-AIAG-PLANT';
DELETE FROM orgauth_authz.role_permission
 WHERE tenant_id = 'T-DEMO'
   AND role_permission_id IN ('RP-AIAG-TOOL-CALL', 'RP-PM-APPROVE-DECIDE',
                              'RP-PM-TOOL-CALL', 'RP-GA-TOOL-CALL');
DELETE FROM orgauth_authz.role_assignment
 WHERE tenant_id = 'T-DEMO' AND role_assignment_id = 'RA-AIAG-ASG';
DELETE FROM orgauth_authz.scope_policy
 WHERE tenant_id = 'T-DEMO' AND policy_id = 'SP-AI-AGENT-PLANT';
DELETE FROM orgauth_authz.role
 WHERE tenant_id = 'T-DEMO' AND role_id = 'ROLE-AI-AGENT';
DELETE FROM orgauth_authz.permission
 WHERE tenant_id = 'T-DEMO'
   AND permission_id IN ('PM-TOOL-CALL-DEMO', 'PM-APPROVAL-DECIDE-DEMO');
DELETE FROM orgauth_authz.resource_type
 WHERE tenant_id = 'T-DEMO'
   AND resource_type_id IN ('RT-TOOL-DEMO', 'RT-APPROVAL-DEMO');

DELETE FROM orgauth_authz.authz_assignment_snapshot
 WHERE tenant_id = 'T-DEMO' AND assignment_id = 'ASG-AI-AGENT';
DELETE FROM orgauth_assign.assignment
 WHERE tenant_id = 'T-DEMO' AND assignment_id = 'ASG-AI-AGENT';
DELETE FROM orgauth_core.party
 WHERE tenant_id = 'T-DEMO' AND party_id = 'P-AI-AGENT';

-- -----------------------------------------------------------------------------
-- 1. 资源类型与功能权限：tool:call（调工具）+ approval:decide（批工单）
--
--    注意：V37 只给 T-SYSTEM 登记了 AI 动作。业务租户必须自己登记，
--    否则 /check 查不到 permission_code → 一律 NO_GRANT_IN_DIMENSION。
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list,
     is_active, created_by, updated_by)
VALUES
    ('RT-TOOL-DEMO',     'T-DEMO', 'tool',     '工具',  '["call"]'::jsonb,   TRUE, 'SEED', 'SEED'),
    ('RT-APPROVAL-DEMO', 'T-DEMO', 'approval', '审批',  '["decide"]'::jsonb, TRUE, 'SEED', 'SEED')
ON CONFLICT (tenant_id, resource_code) DO NOTHING;

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name,
     is_active, created_by, updated_by)
VALUES
    ('PM-TOOL-CALL-DEMO',     'T-DEMO', 'RT-TOOL-DEMO',     'tool:call',       '工具-调用工具', TRUE, 'SEED', 'SEED'),
    ('PM-APPROVAL-DECIDE-DEMO','T-DEMO', 'RT-APPROVAL-DEMO', 'approval:decide', '审批-做出决定', TRUE, 'SEED', 'SEED')
ON CONFLICT (tenant_id, permission_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 2. Agent 主体 + 任职 + 快照
--
--    party_type='AGENT' 是 V38 放开的值（V2 当时只有 PERSON/EXTERNAL）。
--    Agent 也需要一条任职，否则它连"属于哪个组织"都没有，范围策略无从展开。
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('P-AI-AGENT', 'T-DEMO', 'PC-AI-AGENT', 'AGENT', 'AI 助手（演示）', TRUE,
     'SEED', now(), 'SEED', now());

INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, position_id,
     org_nature, legal_entity_id, is_primary, assignment_type,
     record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ASG-AI-AGENT', 'T-DEMO', 'P-AI-AGENT', 'OU-PLANTA', NULL,
     'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE, 'PRIMARY',
     'ACTIVE', 1,
     '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

-- 判定只读快照表（TD-007 之后 visible-orgs / /check 都读快照，不读源表）
INSERT INTO orgauth_authz.authz_assignment_snapshot
    (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
     assignment_type, org_nature, record_status,
     valid_from, valid_to, transaction_from, transaction_to,
     source_message_id, synced_at, legal_entity_id, position_id)
SELECT tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
       assignment_type, org_nature, record_status,
       valid_from, valid_to, transaction_from, transaction_to,
       NULL, now(), legal_entity_id, position_id
  FROM orgauth_assign.assignment
 WHERE tenant_id = 'T-DEMO' AND assignment_id = 'ASG-AI-AGENT'
ON CONFLICT DO NOTHING;

-- -----------------------------------------------------------------------------
-- 3. Agent 专属角色与范围策略（不挂在现有角色上，避免污染非 AI 演示）
--
--    SP-AI-AGENT-PLANT = 电厂A整棵子树；参数约束挂在这条策略上：
--    Agent 只能把东西发给 alice@ 开头的收件人（PREFIX 是字节前缀）。
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ROLE-AI-AGENT', 'T-DEMO', 'AI_AGENT', 'AI 助手', 'ORG',
     TRUE, 'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-AIAG-TOOL-CALL', 'T-DEMO', 'ROLE-AI-AGENT', 'PM-TOOL-CALL-DEMO',
     'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

-- 委托人侧也必须持有 tool:call：Agent 分支取"两侧交集"，
-- 只有 Agent 有权限时交集为空 → DELEGATOR_NO_GRANT_IN_DIMENSION（判定一律 DENY）。
-- 同理给 GROUP_ADMIN 一份，方便用管理员演示普通请求（不勾 Agent 模式）。
INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-PM-TOOL-CALL', 'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-TOOL-CALL-DEMO',
     'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now()),
    ('RP-GA-TOOL-CALL', 'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-TOOL-CALL-DEMO',
     'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

-- 审批人：电厂A厂长（ROLE-PLANT-MANAGER）获得 approval:decide。
-- 与发起人（Agent）不同 → 满足职责分离，否则 decide 会 403。
INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-PM-APPROVE-DECIDE', 'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-APPROVAL-DECIDE-DEMO',
     'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value,
     view_id, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('SP-AI-AGENT-PLANT', 'T-DEMO', 'AI 助手·电厂A子树', 'ORG_TREE',
     '{"org_unit_id":"OU-PLANTA"}'::jsonb, 'V-ADMIN-DEMO', TRUE,
     'SEED', now(), 'SEED', now())
ON CONFLICT (policy_id) DO UPDATE
    SET is_active = TRUE, updated_at = now();

INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RSP-AIAG-PLANT', 'T-DEMO', 'ROLE-AI-AGENT', 'SP-AI-AGENT-PLANT', NULL,
     'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

-- Agent 通过任职拿到该角色
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
     time_window,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RA-AIAG-ASG', 'T-DEMO', 'ROLE-AI-AGENT', 'ASSIGNMENT', 'ASG-AI-AGENT',
     NULL, 'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now());

-- 参数约束：挂在 Agent 的范围策略上 → 判定时与委托人侧的约束求交
INSERT INTO orgauth_authz.param_constraint
    (constraint_id, tenant_id, policy_id, param_name, op, value_json,
     valid_from, valid_to, transaction_from, transaction_to)
VALUES
    ('PC-AI-TO-ALICE', 'T-DEMO', 'SP-AI-AGENT-PLANT', 'to', 'PREFIX', '"alice@"',
     '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity');

-- -----------------------------------------------------------------------------
-- 4. 委托：AI 助手 代 张伟（电厂A厂长）声明
--
--    acting_assignment_id 指向张伟的主职——委托链只认任职，不认人。
--    权限 = Agent 角色 ∩ 张伟角色（只会更严），这是Agent 能力 的红线。
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.agent_delegation
    (delegation_id, tenant_id, agent_id, on_behalf_of, acting_assignment_id,
     granted_by, reason, valid_from, valid_to,
     transaction_from, transaction_to, status)
VALUES
    ('DLG-AI-DEMO', 'T-DEMO', 'P-AI-AGENT', 'P-ZHANGWEI', 'ASG-ZW-PLANTA-MANAGER',
     'P-DEMO-001', 'AI 助手代厂长处理日常审批与邮件', '2024-01-01T00:00:00Z', 'infinity',
     now(), 'infinity', 'ACTIVE');

-- -----------------------------------------------------------------------------
-- 5. 工具目录：mail.send 基线 MEDIUM
--
--    基线必须是 MEDIUM：HIGH 会一直走审批闸门，沙箱里就看不到「执行」按钮，
--    第 ③④ 步（扣减与重放）永远点不出来。
--    演示审批时用一条 UPDATE 临时抬到 HIGH，验完再改回来：
--      UPDATE orgauth_authz.tool_registry SET risk_level='HIGH'
--       WHERE tenant_id='T-DEMO' AND tool_name='mail.send';
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.tool_registry
    (tool_id, tenant_id, tool_name, system_name, risk_level, param_schema, is_active)
VALUES
    ('TOOL-MAIL-SEND', 'T-DEMO', 'mail.send', 'mail', 'MEDIUM',
     '{"to":"string","subject":"string"}'::jsonb, TRUE);

-- -----------------------------------------------------------------------------
-- 6. 配额策略
--
--    QP-AI-AGENT-DAY：按 Agent 计、按工具 mail.send，每天 5 次（精确匹配命中）
--    QP-DEMO-MAIL-DAY：不限主体的默认规则，同样按 mail.send，每天 20 次
--      → 演示"不带 agent_id 的普通请求也受配额约束"（契约 §5.4.11）
--
--    为什么默认规则的 tool_name 也写 'mail.send' 而不是 ''：
--      §5.4.1 声称 tool_name 为空表示"按动作汇总"，但当前 QuotaMapper.selectPolicyDefault
--      仍然按 tool 精确匹配，且没有任何调用点传 ''——写 '' 的策略永远不会被命中（死数据）。
--      已作为"契约与实现不一致"单独登记；在它修好之前，种子必须写精确工具名。
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.quota_policy
    (quota_policy_id, tenant_id, principal, action_code, tool_name, window_kind,
     limit_amount, is_active, created_by, updated_by)
VALUES
    ('QP-AI-AGENT-DAY',   'T-DEMO', 'P-AI-AGENT', 'tool:call', 'mail.send', 'DAY', 5,  TRUE, 'SEED', 'SEED'),
    ('QP-DEMO-MAIL-DAY',  'T-DEMO', NULL,         'tool:call', 'mail.send', 'DAY', 20, TRUE, 'SEED', 'SEED');

-- -----------------------------------------------------------------------------
-- 7. 自检（缺一条就抛，避免"跑完了但点不通"）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    v_tool        INT;
    v_quota       INT;
    v_param       INT;
    v_dlg         INT;
    v_perm        INT;
    v_agent_asg   INT;
    v_agent_perm  INT;
    v_deleg_perm  INT;
BEGIN
    -- 基线必须是 MEDIUM：HIGH 会让执行永远停在审批闸门，第 ③④ 步点不出来
    SELECT count(*) INTO v_tool FROM orgauth_authz.tool_registry
      WHERE tenant_id = 'T-DEMO' AND tool_name = 'mail.send' AND risk_level = 'MEDIUM';

    -- 两条配额都必须按具体工具（tool_name='' 当前实现命中不到，见文件头 6 的说明）
    SELECT count(*) INTO v_quota FROM orgauth_authz.quota_policy
      WHERE tenant_id = 'T-DEMO' AND action_code = 'tool:call'
        AND tool_name = 'mail.send' AND is_active;

    SELECT count(*) INTO v_param FROM orgauth_authz.param_constraint
      WHERE tenant_id = 'T-DEMO' AND constraint_id = 'PC-AI-TO-ALICE';

    SELECT count(*) INTO v_dlg FROM orgauth_authz.agent_delegation
      WHERE tenant_id = 'T-DEMO' AND delegation_id = 'DLG-AI-DEMO' AND status = 'ACTIVE';

    SELECT count(*) INTO v_perm FROM orgauth_authz.permission
      WHERE tenant_id = 'T-DEMO' AND permission_code IN ('tool:call', 'approval:decide');

    SELECT count(*) INTO v_agent_asg FROM orgauth_authz.authz_assignment_snapshot
      WHERE tenant_id = 'T-DEMO' AND assignment_id = 'ASG-AI-AGENT';

    -- 交集两侧都必须有 tool:call，否则 Agent 判定一律 DENY（这一次踩的就是这个）
    SELECT count(*) INTO v_agent_perm FROM orgauth_authz.role_permission rp
      JOIN orgauth_authz.role r ON r.role_id = rp.role_id AND r.tenant_id = rp.tenant_id
     WHERE rp.tenant_id = 'T-DEMO' AND r.role_code = 'AI_AGENT'
       AND rp.permission_id = 'PM-TOOL-CALL-DEMO';
    SELECT count(*) INTO v_deleg_perm FROM orgauth_authz.role_permission rp
      JOIN orgauth_authz.role r ON r.role_id = rp.role_id AND r.tenant_id = rp.tenant_id
     WHERE rp.tenant_id = 'T-DEMO' AND r.role_code = 'PLANT_MANAGER'
       AND rp.permission_id = 'PM-TOOL-CALL-DEMO';

    IF v_tool <> 1 THEN RAISE EXCEPTION 'AI 演示数据自检失败：mail.send 基线不是 MEDIUM（%）', v_tool; END IF;
    IF v_quota <> 2 THEN RAISE EXCEPTION 'AI 演示数据自检失败：按 mail.send 的配额策略应为 2 条（实际 %）', v_quota; END IF;
    IF v_param <> 1 THEN RAISE EXCEPTION 'AI 演示数据自检失败：参数约束缺失'; END IF;
    IF v_dlg <> 1 THEN RAISE EXCEPTION 'AI 演示数据自检失败：委托缺失'; END IF;
    IF v_perm <> 2 THEN RAISE EXCEPTION 'AI 演示数据自检失败：tool:call / approval:decide 未登记（%）', v_perm; END IF;
    IF v_agent_asg <> 1 THEN RAISE EXCEPTION 'AI 演示数据自检失败：Agent 任职快照缺失（判定读快照，不读源表）'; END IF;
    IF v_agent_perm <> 1 THEN RAISE EXCEPTION 'AI 演示数据自检失败：AI_AGENT 未持有 tool:call'; END IF;
    IF v_deleg_perm <> 1 THEN RAISE EXCEPTION 'AI 演示数据自检失败：委托人侧（PLANT_MANAGER）未持有 tool:call，Agent 交集必为空'; END IF;

    RAISE NOTICE 'AI 演示数据就绪：mail.send(MEDIUM) / 配额 2 条 / 参数约束 1 条 / 委托 1 条 / 两侧均有 tool:call';
END
$do$;

RESET app.current_tenant;
