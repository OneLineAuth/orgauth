-- =============================================================================
-- V30 · 隔离单元计数的边界返工与初始回填（2026-11-16）
--
-- 背景：V29（初版）在 orgauth_org.isolation_unit 上建触发器，由 org 侧函数写
--       orgauth_authz.isolation_unit_stat —— 这是 org → authz 的跨 schema 写，
--       违反 ADR-013 F1「业务域之间的一切写：零例外」，也与「隔离边界在 authz
--       内自洽、不做跨 schema 触发器」的裁决冲突。
--
-- 本文件做两件事（均幂等）：
--   1. 清理已部署环境残留的 org 侧触发器/函数（DROP ... IF EXISTS，可重复执行）；
--      新版 V29 已不再创建它们，只在 authz 内建快照同步触发器。
--   2. 初始回填 orgauth_authz.isolation_unit_stat：
--      按现有 authz_org_isolation_snapshot 当前行（transaction_to='infinity'
--      且 record_status='ACTIVE'）逐租户 COUNT(DISTINCT isolation_unit_id)，
--      ON CONFLICT 幂等 upsert；不读、不写任何 orgauth_org 对象。
--
-- 读路径不变：/check 仍只对 isolation_unit_stat 做 (tenant_id) 主键点查；
--            查不到按 0（收紧），不回退全表 COUNT(DISTINCT)。
-- 不加任何 org 侧触发器。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- 1. 清理旧版跨 schema 写入（已部署环境回退；新环境为 no-op）
-- -----------------------------------------------------------------------------
DROP TRIGGER IF EXISTS tg_iu_unit_stat ON orgauth_org.isolation_unit;
DROP FUNCTION IF EXISTS orgauth_org.fn_iu_unit_stat_trigger();
DROP FUNCTION IF EXISTS orgauth_org.fn_iu_recount_unit_stat(VARCHAR);

-- -----------------------------------------------------------------------------
-- 2. 初始回填：逐租户设置 RLS 上下文，按 authz 本 schema 快照重算
--    （isolation_unit_stat 已 FORCE RLS；不设 app.current_tenant 会读到 0 行）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    r_tenant record;
    v_count  integer;
BEGIN
    FOR r_tenant IN SELECT tenant_id FROM orgauth_core.tenant ORDER BY tenant_id LOOP
        PERFORM set_config('app.current_tenant', r_tenant.tenant_id, true);

        SELECT count(DISTINCT s.isolation_unit_id) INTO v_count
          FROM orgauth_authz.authz_org_isolation_snapshot s
         WHERE s.tenant_id = r_tenant.tenant_id
           AND s.transaction_to = 'infinity'::timestamptz
           AND s.record_status = 'ACTIVE';

        INSERT INTO orgauth_authz.isolation_unit_stat (tenant_id, unit_count, updated_at)
        VALUES (r_tenant.tenant_id, v_count, now())
        ON CONFLICT (tenant_id) DO UPDATE
            SET unit_count = EXCLUDED.unit_count,
                updated_at = now();
    END LOOP;

    PERFORM set_config('app.current_tenant', '', true);
END
$do$;

-- -----------------------------------------------------------------------------
-- 3. 边界断言（迁移自检；期望 0）：org schema 不得再有写 authz 的触发器/函数
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    v_bad integer;
BEGIN
    SELECT count(*) INTO v_bad
      FROM pg_proc p
      JOIN pg_namespace n ON n.oid = p.pronamespace
     WHERE n.nspname = 'orgauth_org'
       AND p.proname IN ('fn_iu_unit_stat_trigger', 'fn_iu_recount_unit_stat');

    IF v_bad > 0 THEN
        RAISE EXCEPTION 'V30 边界断言失败：orgauth_org 仍残留 % 个隔离计数函数', v_bad;
    END IF;

    SELECT count(*) INTO v_bad
      FROM pg_trigger t
      JOIN pg_class c ON c.oid = t.tgrelid
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_org'
       AND c.relname = 'isolation_unit'
       AND t.tgname = 'tg_iu_unit_stat';

    IF v_bad > 0 THEN
        RAISE EXCEPTION 'V30 边界断言失败：orgauth_org.isolation_unit 仍残留跨 schema 触发器';
    END IF;
END
$do$;

COMMENT ON TABLE orgauth_authz.isolation_unit_stat
    IS 'V29/V30 租户级当前隔离单元计数：/check 主键点查一行；唯一写入方 = authz_org_isolation_snapshot 同步触发器；V30 按快照幂等回填';
