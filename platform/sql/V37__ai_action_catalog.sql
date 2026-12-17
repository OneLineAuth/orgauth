-- =============================================================================
-- OrgAuth· V37 · AI 能力：动作/资源目录扩展
-- 依据：AI 能力的动作目录约定 + 《AI权限引擎开发计划 v1.0》§二「新增动作」
-- 前置：V5（resource_type / permission）、V7（启用 FORCE RLS）→ 本脚本在会话内设置
--       app.current_tenant，结束时 RESET（Flyway 单连接复用，必须复位）
-- 幂等：全部 INSERT ... ON CONFLICT DO NOTHING（依赖 U05/U06 唯一约束）
--
-- 只登记 5 个动作（= permission 行的 resource:action），不预置任何 role_permission /
-- role_scope_policy：与 V8 §5「角色与权限的关系属业务配置，不在此预置」保持同一条纪律。
-- 少了这层纪律，任何一次迁移都会顺手把某个客户不该有的权限发给 SYS_ADMIN。
--
-- 为什么是数据而不是枚举：动作在库里就是 orgauth_authz.permission.permission_code，
-- 判定 SQL 按字符串 JOIN（见 AuthzQueryMapper.xml），代码里只校验非空、没有白名单。
-- 因此"新增动作"= 加数据行，判定主链路零改动；未登记的动作不会 400，而是查不到授权。
-- =============================================================================

SET search_path = orgauth_core, orgauth_org, orgauth_authz, public;
SET app.current_tenant = 'T-SYSTEM';

-- -----------------------------------------------------------------------------
-- 1. 资源类型：AI 场景的 5 个新资源
--    action_list 与下面 permission 的 action 段必须一致（它只是给控制台做下拉用的清单，
--    不参与判定；判定只看 permission_code）。
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active, created_by, updated_by)
VALUES
    ('RT-MODEL-0000000000000000000001',  'T-SYSTEM', 'model',  '模型',
     '["invoke"]'::jsonb,  TRUE, 'SYSTEM', 'SYSTEM'),
    ('RT-TOOL-00000000000000000000001',  'T-SYSTEM', 'tool',   '工具',
     '["call"]'::jsonb,    TRUE, 'SYSTEM', 'SYSTEM'),
    ('RT-KB-000000000000000000000001',   'T-SYSTEM', 'kb',     '知识库',
     '["retrieve"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM'),
    ('RT-REPORT-0000000000000000000001', 'T-SYSTEM', 'report', '报表',
     '["query"]'::jsonb,   TRUE, 'SYSTEM', 'SYSTEM'),
    ('RT-QUOTA-00000000000000000000001', 'T-SYSTEM', 'quota',  '额度',
     '["consume"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM')
ON CONFLICT (tenant_id, resource_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 2. 功能权限项：model:invoke / tool:call / kb:retrieve / report:query / quota:consume
--    （permission_code 有 CHECK (permission_code LIKE '%:%')，格式必须带冒号）
-- -----------------------------------------------------------------------------
INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active, created_by, updated_by)
VALUES
    ('P-MODEL-INVOKE-0001',   'T-SYSTEM', 'RT-MODEL-0000000000000000000001',  'model:invoke',  '模型-调模型',     TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-TOOL-CALL-0001',      'T-SYSTEM', 'RT-TOOL-00000000000000000000001',  'tool:call',     '工具-调工具',     TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-KB-RETRIEVE-0001',    'T-SYSTEM', 'RT-KB-000000000000000000000001',   'kb:retrieve',   '知识库-检索知识库', TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-REPORT-QUERY-0001',   'T-SYSTEM', 'RT-REPORT-0000000000000000000001', 'report:query',  '报表-问数',       TRUE, 'SYSTEM', 'SYSTEM'),
    ('P-QUOTA-CONSUME-0001',  'T-SYSTEM', 'RT-QUOTA-00000000000000000000001', 'quota:consume', '额度-消耗额度',   TRUE, 'SYSTEM', 'SYSTEM')
ON CONFLICT (tenant_id, permission_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 3. 复位会话变量（FORCE RLS 下不复位会影响后续脚本）
-- -----------------------------------------------------------------------------
RESET app.current_tenant;
