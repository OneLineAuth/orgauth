-- =============================================================================
-- demo-reset：清空 T-DEMO 的演示/叠加数据，供每轮测试先重置再播种。
-- 只删 tenant_id = 'T-DEMO'；按外键依赖先子后父。
-- 用法：psql -f demo-reset.sql → demo-seed.sql → ai-demo-seed.sql
-- =============================================================================
DO $do$
BEGIN
    IF to_regclass('orgauth_authz.tool_execution') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.tool_execution WHERE tenant_id = ''T-DEMO''';
    END IF;
    IF to_regclass('orgauth_authz.quota_consume') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.quota_consume WHERE tenant_id = ''T-DEMO''';
    END IF;
    IF to_regclass('orgauth_authz.quota_bucket') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.quota_bucket WHERE tenant_id = ''T-DEMO''';
    END IF;
    IF to_regclass('orgauth_authz.quota_policy') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.quota_policy WHERE tenant_id = ''T-DEMO''';
    END IF;
    IF to_regclass('orgauth_authz.approval_ticket') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.approval_ticket WHERE tenant_id = ''T-DEMO''';
    END IF;
    -- 必须先于 scope_policy：param_constraint 有 FK 指向 scope_policy
    IF to_regclass('orgauth_authz.param_constraint') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.param_constraint WHERE tenant_id = ''T-DEMO''';
    END IF;
    IF to_regclass('orgauth_authz.tool_registry') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.tool_registry WHERE tenant_id = ''T-DEMO''';
    END IF;
    IF to_regclass('orgauth_authz.agent_delegation') IS NOT NULL THEN
        EXECUTE 'DELETE FROM orgauth_authz.agent_delegation WHERE tenant_id = ''T-DEMO''';
    END IF;
    EXECUTE 'DELETE FROM orgauth_authz.role_assignment WHERE tenant_id = ''T-DEMO''';
    EXECUTE 'DELETE FROM orgauth_authz.role_scope_policy WHERE tenant_id = ''T-DEMO''';
    EXECUTE 'DELETE FROM orgauth_authz.role_permission WHERE tenant_id = ''T-DEMO''';
    EXECUTE 'DELETE FROM orgauth_authz.role WHERE tenant_id = ''T-DEMO''';
    EXECUTE 'DELETE FROM orgauth_authz.scope_policy WHERE tenant_id = ''T-DEMO''';
END
$do$;

DO $do$
DECLARE
    n BIGINT;
BEGIN
    SELECT count(*) INTO n FROM orgauth_authz.param_constraint WHERE tenant_id = 'T-DEMO';
    IF n <> 0 THEN RAISE EXCEPTION '重置后 param_constraint 仍有 % 行', n; END IF;
    SELECT count(*) INTO n FROM orgauth_authz.quota_bucket WHERE tenant_id = 'T-DEMO';
    IF n <> 0 THEN RAISE EXCEPTION '重置后 quota_bucket 仍有 % 行', n; END IF;
    SELECT count(*) INTO n FROM orgauth_authz.tool_execution WHERE tenant_id = 'T-DEMO';
    IF n <> 0 THEN RAISE EXCEPTION '重置后 tool_execution 仍有 % 行', n; END IF;
    SELECT count(*) INTO n FROM orgauth_authz.agent_delegation WHERE tenant_id = 'T-DEMO';
    IF n <> 0 THEN RAISE EXCEPTION '重置后 agent_delegation 仍有 % 行', n; END IF;
    SELECT count(*) INTO n FROM orgauth_authz.scope_policy WHERE tenant_id = 'T-DEMO';
    IF n <> 0 THEN RAISE EXCEPTION '重置后 scope_policy 仍有 % 行', n; END IF;
    RAISE NOTICE 'demo-reset 完成：T-DEMO 演示/叠加数据已清空';
END
$do$;
