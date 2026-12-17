-- =============================================================================
-- OrgAuth· V7 · RLS 策略 + 数据库角色 + 授权
-- v1.1.1（11/05 修正 D9：回收业务表 DELETE）
-- 依据：冻结包 §9 RLS 落地细则（9.1 策略模板 / 9.2 连接池与事务 / 9.3 豁免清单）
-- 前置：V1~V6 已执行
-- 幂等：角色用 pg_roles 判存在；策略用 DROP POLICY IF EXISTS + CREATE；GRANT/REVOKE 天然幂等
--
-- 【应用侧硬约定】连接池必须在事务开始处执行：
--     SET LOCAL app.current_tenant = :tenant_id;
-- 禁止使用会话级 SET（连接池复用会串租户，RLS 最经典翻车点，§9.2）。
-- 缺失该设置时 current_setting(..., true) 返回 NULL，策略判定为 UNKNOWN → 零行，Fail-closed。
-- =============================================================================

SET search_path = public;

-- -----------------------------------------------------------------------------
-- 1. 数据库角色
--    orgauth_migrator : 迁移/表 owner（Flyway 使用），不参与业务
--    orgauth_app      : 应用角色（非表 owner，受 FORCE RLS 约束）
--    orgauth_sys      : 系统角色（状态翻转 Job / 日对账 / 分区维护），BYPASSRLS
--    orgauth_audit    : 审计角色（跨租户排障查询），BYPASSRLS
--    说明：脚本只建 NOLOGIN 角色，口令与 pg_hba 由环境侧注入，避免凭据入库
-- -----------------------------------------------------------------------------
DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_migrator') THEN
        EXECUTE 'CREATE ROLE orgauth_migrator NOLOGIN';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_app') THEN
        EXECUTE 'CREATE ROLE orgauth_app NOLOGIN';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_sys') THEN
        EXECUTE 'CREATE ROLE orgauth_sys NOLOGIN';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_audit') THEN
        EXECUTE 'CREATE ROLE orgauth_audit NOLOGIN';
    END IF;
END
$do$;

-- 角色职责备忘（不写库注释：COMMENT ON ROLE 在非超级用户下可能被拒，避免多环境试跑失败）
--   orgauth_migrator : 迁移/表 owner（Flyway 专用），不承载业务连接
--   orgauth_app      : 应用连接角色，非表 owner，全部业务表 FORCE RLS，依赖 app.current_tenant 隔离
--   orgauth_sys      : 状态翻转 Job / 日对账 / 分区维护，BYPASSRLS，使用须留审计
--   orgauth_audit    : 跨租户排障与合规查询，BYPASSRLS，只读
--
-- BYPASSRLS 需要超级用户权限；非超级用户环境降级为 WARNING（由 DBA 补执行），不中断迁移
DO $do$
BEGIN
    EXECUTE 'ALTER ROLE orgauth_sys   BYPASSRLS';
    EXECUTE 'ALTER ROLE orgauth_audit BYPASSRLS';
EXCEPTION
    WHEN insufficient_privilege THEN
        RAISE WARNING '当前账号无权限设置 BYPASSRLS，请由 DBA 执行：ALTER ROLE orgauth_sys BYPASSRLS; ALTER ROLE orgauth_audit BYPASSRLS;';
END
$do$;

-- -----------------------------------------------------------------------------
-- 2. Schema 权限
-- -----------------------------------------------------------------------------
GRANT USAGE ON SCHEMA orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, orgauth_int TO orgauth_app, orgauth_sys, orgauth_audit;
GRANT USAGE ON SCHEMA orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, orgauth_int TO orgauth_migrator;
GRANT CREATE ON SCHEMA orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, orgauth_int TO orgauth_migrator;
-- 分区维护 Job 需要在 orgauth_authz 建月分区
GRANT CREATE ON SCHEMA orgauth_authz TO orgauth_sys;

-- -----------------------------------------------------------------------------
-- 3. 表权限
-- -----------------------------------------------------------------------------
-- 应用角色：默认只给 SELECT / INSERT / UPDATE，**不授予 DELETE / TRUNCATE**
-- （D9：物理删除闸门；唯一例外见 3.1 的 org_change_lock 白名单）
GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA orgauth_core TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA orgauth_org  TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA orgauth_assign TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA orgauth_authz TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA orgauth_int  TO orgauth_app;

GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA orgauth_core TO orgauth_sys;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA orgauth_org  TO orgauth_sys;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA orgauth_assign TO orgauth_sys;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA orgauth_authz TO orgauth_sys;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA orgauth_int  TO orgauth_sys;

GRANT SELECT ON ALL TABLES IN SCHEMA orgauth_core TO orgauth_audit;
GRANT SELECT ON ALL TABLES IN SCHEMA orgauth_org  TO orgauth_audit;
GRANT SELECT ON ALL TABLES IN SCHEMA orgauth_assign TO orgauth_audit;
GRANT SELECT ON ALL TABLES IN SCHEMA orgauth_authz TO orgauth_audit;
GRANT SELECT ON ALL TABLES IN SCHEMA orgauth_int  TO orgauth_audit;

-- §9.3 豁免：tenant 不给应用写权限，只读 + 仅允许递增 policy_version（B8 要求同事务 +1）
REVOKE INSERT, UPDATE, DELETE ON orgauth_core.tenant FROM orgauth_app;
GRANT  UPDATE (policy_version, updated_by, updated_at) ON orgauth_core.tenant TO orgauth_app;

-- §9.3 豁免：module_registry 为全局元数据，应用只读
REVOKE INSERT, UPDATE, DELETE ON orgauth_core.module_registry FROM orgauth_app;

-- 审计表只追加：应用侧连 UPDATE 也不给（DELETE 由下面的 D9 全局回收统一覆盖）
REVOKE UPDATE ON orgauth_core.audit_log FROM orgauth_app;
-- 分区表：父表与各分区都要回收 UPDATE（PG 对经由父表的路由操作会同时校验分区 ACL）
REVOKE UPDATE ON orgauth_authz.authz_decision_log,
                  orgauth_authz.authz_decision_log_p202611,
                  orgauth_authz.authz_decision_log_p202612,
                  orgauth_authz.authz_decision_log_p202701,
                  orgauth_authz.authz_decision_log_default
    FROM orgauth_app;

-- -----------------------------------------------------------------------------
-- 3.1 D9（v1.1.1）：物理删除闸门 —— 回收全部业务表的 DELETE / TRUNCATE
--     「绝不物理删除」的第三层防线（前两层：服务层拦截、静态扫描）。
--     为什么逐表 REVOKE：ALL TABLES 只作用于“此刻已存在”的表，默认权限又是每 schema
--     的粗粒度开关，无法表达单表白名单；逐表回收才能保证零遗漏。
--     遍历 5 个 schema 的全部表（含分区子表，relkind r/p），排除唯一白名单。
--     白名单：orgauth_org.org_change_lock —— 变更 EFFECTIVE/REJECTED/ROLLED_BACK 时
--     必须 DELETE 锁行释放互斥锁，这是设计允许的唯一物理删除，故在其后单独 GRANT。
--     outbox_message / dead_letter 同样不得删行：投递成功只改 status='ACKED'，
--     死信只改 resolved_by / resolved_at。
--     TRUNCATE 不受 RLS 约束且绕过 WHERE，属于删除后门，与 DELETE 一并回收。
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    r  record;
    cnt bigint := 0;
BEGIN
    FOR r IN
        SELECT n2.nspname AS sch, c.relname AS tbl
          FROM pg_class c
          JOIN pg_namespace n2 ON n2.oid = c.relnamespace
         WHERE n2.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
           AND c.relkind IN ('r','p')
           AND NOT (n2.nspname = 'orgauth_org' AND c.relname = 'org_change_lock')
    LOOP
        EXECUTE format('REVOKE DELETE, TRUNCATE ON %I.%I FROM orgauth_app', r.sch, r.tbl);
        cnt := cnt + 1;
    END LOOP;
    RAISE NOTICE 'D9: 已回收 % 个关系的 DELETE/TRUNCATE 权限（白名单 orgauth_org.org_change_lock 除外）', cnt;
END
$do$;

-- 白名单（唯一例外）：锁表必须可删，否则变更结束后互斥锁无法释放
GRANT DELETE ON orgauth_org.org_change_lock TO orgauth_app;

-- 未来新建的分区/表自动继承授权：应用侧只给 SELECT/INSERT/UPDATE（不含 DELETE/TRUNCATE）
ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_authz GRANT SELECT, INSERT, UPDATE ON TABLES TO orgauth_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_authz GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO orgauth_sys;
ALTER DEFAULT PRIVILEGES IN SCHEMA orgauth_authz GRANT SELECT ON TABLES TO orgauth_audit;

-- -----------------------------------------------------------------------------
-- 4. RLS 策略（§9.1 模板：ENABLE + FORCE + tenant 谓词）
--    豁免：orgauth_core.tenant（按 tenant_id 过滤自身会死锁）、orgauth_core.module_registry（无 tenant）
--    共 28 张表，与 checks/verify.sql 第 5 项的期望值一致
-- -----------------------------------------------------------------------------

-- 4.1 orgauth_core --------------------------------------------------------
ALTER TABLE orgauth_core.legal_entity ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_core.legal_entity FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_legal_entity_tenant ON orgauth_core.legal_entity;
CREATE POLICY p_legal_entity_tenant ON orgauth_core.legal_entity
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_core.party ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_core.party FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_party_tenant ON orgauth_core.party;
CREATE POLICY p_party_tenant ON orgauth_core.party
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_core.custom_field_schema ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_core.custom_field_schema FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_custom_field_schema_tenant ON orgauth_core.custom_field_schema;
CREATE POLICY p_custom_field_schema_tenant ON orgauth_core.custom_field_schema
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_core.tenant_module_license ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_core.tenant_module_license FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_tenant_module_license_tenant ON orgauth_core.tenant_module_license;
CREATE POLICY p_tenant_module_license_tenant ON orgauth_core.tenant_module_license
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_core.audit_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_core.audit_log FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_audit_log_tenant ON orgauth_core.audit_log;
CREATE POLICY p_audit_log_tenant ON orgauth_core.audit_log
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_core.outbox_message ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_core.outbox_message FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_outbox_message_tenant ON orgauth_core.outbox_message;
CREATE POLICY p_outbox_message_tenant ON orgauth_core.outbox_message
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_core.dead_letter ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_core.dead_letter FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_dead_letter_tenant ON orgauth_core.dead_letter;
CREATE POLICY p_dead_letter_tenant ON orgauth_core.dead_letter
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- 4.2 orgauth_org ---------------------------------------------------------
ALTER TABLE orgauth_org.org_view_definition ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_view_definition FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_view_definition_tenant ON orgauth_org.org_view_definition;
CREATE POLICY p_org_view_definition_tenant ON orgauth_org.org_view_definition
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_unit ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_unit FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_unit_tenant ON orgauth_org.org_unit;
CREATE POLICY p_org_unit_tenant ON orgauth_org.org_unit
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.position ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.position FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_position_tenant ON orgauth_org.position;
CREATE POLICY p_position_tenant ON orgauth_org.position
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_hierarchy ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_hierarchy FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_hierarchy_tenant ON orgauth_org.org_hierarchy;
CREATE POLICY p_org_hierarchy_tenant ON orgauth_org.org_hierarchy
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_change_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_change_event FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_change_event_tenant ON orgauth_org.org_change_event;
CREATE POLICY p_org_change_event_tenant ON orgauth_org.org_change_event
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_change_mapping ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_change_mapping FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_change_mapping_tenant ON orgauth_org.org_change_mapping;
CREATE POLICY p_org_change_mapping_tenant ON orgauth_org.org_change_mapping
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_change_impact_item ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_change_impact_item FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_change_impact_item_tenant ON orgauth_org.org_change_impact_item;
CREATE POLICY p_org_change_impact_item_tenant ON orgauth_org.org_change_impact_item
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_change_lock ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_change_lock FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_change_lock_tenant ON orgauth_org.org_change_lock;
CREATE POLICY p_org_change_lock_tenant ON orgauth_org.org_change_lock
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_org.org_structure_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_org.org_structure_version FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_structure_version_tenant ON orgauth_org.org_structure_version;
CREATE POLICY p_org_structure_version_tenant ON orgauth_org.org_structure_version
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- 4.3 orgauth_assign ------------------------------------------------------
ALTER TABLE orgauth_assign.assignment ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_assign.assignment FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_assignment_tenant ON orgauth_assign.assignment;
CREATE POLICY p_assignment_tenant ON orgauth_assign.assignment
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_assign.org_membership ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_assign.org_membership FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_org_membership_tenant ON orgauth_assign.org_membership;
CREATE POLICY p_org_membership_tenant ON orgauth_assign.org_membership
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_assign.reporting_relationship ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_assign.reporting_relationship FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_reporting_relationship_tenant ON orgauth_assign.reporting_relationship;
CREATE POLICY p_reporting_relationship_tenant ON orgauth_assign.reporting_relationship
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- 4.4 orgauth_authz -------------------------------------------------------
ALTER TABLE orgauth_authz.resource_type ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.resource_type FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_resource_type_tenant ON orgauth_authz.resource_type;
CREATE POLICY p_resource_type_tenant ON orgauth_authz.resource_type
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.permission ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.permission FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_permission_tenant ON orgauth_authz.permission;
CREATE POLICY p_permission_tenant ON orgauth_authz.permission
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.role ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.role FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_role_tenant ON orgauth_authz.role;
CREATE POLICY p_role_tenant ON orgauth_authz.role
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.role_permission ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.role_permission FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_role_permission_tenant ON orgauth_authz.role_permission;
CREATE POLICY p_role_permission_tenant ON orgauth_authz.role_permission
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.scope_policy ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.scope_policy FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_scope_policy_tenant ON orgauth_authz.scope_policy;
CREATE POLICY p_scope_policy_tenant ON orgauth_authz.scope_policy
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.role_scope_policy ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.role_scope_policy FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_role_scope_policy_tenant ON orgauth_authz.role_scope_policy;
CREATE POLICY p_role_scope_policy_tenant ON orgauth_authz.role_scope_policy
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.role_assignment ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.role_assignment FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_role_assignment_tenant ON orgauth_authz.role_assignment;
CREATE POLICY p_role_assignment_tenant ON orgauth_authz.role_assignment
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- §9.3：决策日志开启 RLS，但审计角色 BYPASSRLS 以便跨租户排障
ALTER TABLE orgauth_authz.authz_decision_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.authz_decision_log FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_authz_decision_log_tenant ON orgauth_authz.authz_decision_log;
CREATE POLICY p_authz_decision_log_tenant ON orgauth_authz.authz_decision_log
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- 4.5 orgauth_int ---------------------------------------------------------
ALTER TABLE orgauth_int.integration_mapping ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_int.integration_mapping FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_integration_mapping_tenant ON orgauth_int.integration_mapping;
CREATE POLICY p_integration_mapping_tenant ON orgauth_int.integration_mapping
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- -----------------------------------------------------------------------------
-- 5. 豁免与守卫说明（写进库注释，便于 DBA 交接）
--    orgauth_core.tenant        : 不开 RLS（自过滤会死锁，§9.3）；应用只读 + 仅可写 policy_version
--    orgauth_core.module_registry: 不开 RLS（全局元数据，无 tenant_id，§9.3）
--    其余 28 张表                : ENABLE + FORCE（表 owner 亦受限，防漏配）
-- -----------------------------------------------------------------------------
COMMENT ON TABLE orgauth_core.tenant IS '租户（集团）表：平台级隔离根，非时态；§9.3 规定本表不开 RLS（自过滤会死锁），改为应用只读 + 仅可写 policy_version';
COMMENT ON TABLE orgauth_core.module_registry IS '模块注册表：全局元数据（无 tenant_id，§9.3 规定不开 RLS），应用侧只读，不物理删除';

-- 迁移回填（V11/V45）需要临时切换到 BYPASSRLS 的 sys 角色；
-- 该 membership 必须由超级用户在建库第 0 步授予（migrator 无 admin option）。
