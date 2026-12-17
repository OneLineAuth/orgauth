-- =============================================================================
-- V30 静默验证：隔离单元计数由 authz 内快照触发器维护（可重复执行）
--
-- 用法（默认 T-DEMO，可覆盖租户）：
--   psql -h 127.0.0.1 -U orgauth_migrator -d orgauth \
--        -v tenant=T-PERF -f platform/sql/ops/verify_v30_isolation_unit_stat.sql
--
-- 期望（同一事务内，最后 ROLLBACK，不改任何数据）：
--   baseline          = 当前 unit_count
--   after_create      = baseline + 1
--   after_deactivate  = baseline
--
-- 机制：脚本模拟 authz 的隔离归属快照同步链路写入 authz_org_isolation_snapshot；
--       同步语句结束后，authz 内语句级触发器重算 isolation_unit_stat。
--       脚本不写、不依赖任何 org → authz 触发器。
-- =============================================================================
\set ON_ERROR_STOP on
\if :{?tenant}
\else
    \set tenant 'T-DEMO'
\endif

BEGIN;
SET app.current_tenant = :'tenant';

-- 0) 基线
SELECT 'baseline' AS step, unit_count
  FROM orgauth_authz.isolation_unit_stat WHERE tenant_id = :'tenant';

-- 1) 建隔离单元（org 侧；同步尚未落快照，计数不应变化）
INSERT INTO orgauth_org.isolation_unit
    (isolation_unit_id, tenant_id, unit_code, unit_name,
     parent_unit_id, path, depth, is_root, is_active)
SELECT 'IU-V30-VERIFY', :'tenant', 'V30VERIFY', 'V30 验证单元',
       r.isolation_unit_id, (r.path::text || '.V30VERIFY')::ltree, 2, FALSE, TRUE
  FROM orgauth_org.isolation_unit r
 WHERE r.tenant_id = :'tenant' AND r.is_root;

-- 2) 快照同步链路落快照（org_unit_id 为逻辑引用，测试用假节点）
INSERT INTO orgauth_authz.authz_org_isolation_snapshot
    (tenant_id, org_unit_id, version_no, isolation_unit_id, isolation_path,
     record_status, valid_from, valid_to, transaction_from, transaction_to, synced_at)
VALUES
    (:'tenant','OU-V30-VERIFY-1',1,'IU-V30-VERIFY','ROOT.V30VERIFY'::ltree,'ACTIVE',
     now(),'infinity',now(),'infinity',now()),
    (:'tenant','OU-V30-VERIFY-2',1,'IU-V30-VERIFY','ROOT.V30VERIFY'::ltree,'ACTIVE',
     now(),'infinity',now(),'infinity',now());

-- 期望：baseline + 1
SELECT 'after_create' AS step, unit_count
  FROM orgauth_authz.isolation_unit_stat WHERE tenant_id = :'tenant';

-- 3) 停用隔离单元：归属迁回根单元，快照仍为当前行（只改 isolation_unit_id）
UPDATE orgauth_org.isolation_unit
   SET is_active = FALSE, updated_at = now()
 WHERE tenant_id = :'tenant' AND isolation_unit_id = 'IU-V30-VERIFY';

UPDATE orgauth_authz.authz_org_isolation_snapshot
   SET isolation_unit_id = (SELECT r.isolation_unit_id FROM orgauth_org.isolation_unit r
                             WHERE r.tenant_id = :'tenant' AND r.is_root),
       isolation_path    = (SELECT r.path FROM orgauth_org.isolation_unit r
                             WHERE r.tenant_id = :'tenant' AND r.is_root),
       synced_at = now()
 WHERE tenant_id = :'tenant' AND isolation_unit_id = 'IU-V30-VERIFY';

-- 期望：回到 baseline
SELECT 'after_deactivate' AS step, unit_count
  FROM orgauth_authz.isolation_unit_stat WHERE tenant_id = :'tenant';

ROLLBACK;
