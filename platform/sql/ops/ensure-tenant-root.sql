-- =============================================================================
-- 运维脚本 · 为指定租户幂等补建 ROOT 隔离单元
--
-- 用途（ADR-015 / V26 fail-closed 的前置条件）：
--   新建租户后，如果该租户没有 ROOT 隔离单元，插入 org_unit 会被
--   tg_org_unit_default_isolation 拒绝（“租户 % 不存在 ROOT 隔离单元”）。
--   本脚本按 tenant_id 补 1 个 unit_code=ROOT 的根单元；已存在则跳过。
--
-- 只建 ROOT，不迁移任何已存在组织节点的归属，也不写快照：
--   · 存量节点的归属由 V25 回填/迁移脚本负责；
--   · 新建节点的归属仍然只由 BEFORE INSERT 触发器写入（唯一写入路径）。
--
-- 执行（建议用 orgauth_migrator；脚本内部 SET LOCAL 租户上下文以通过 FORCE RLS）：
--   psql -h 127.0.0.1 -U orgauth_migrator -d orgauth \
--        -v tenant_id='T-DEMO' -f platform/sql/ops/ensure-tenant-root.sql
--
-- 幂等：已存在 is_root=true 的租户直接跳过；重复执行结果一致。
-- =============================================================================

\set ON_ERROR_STOP on

\if :{?tenant_id}
\else
\echo '用法: psql ... -v tenant_id=<tenant_id> -f ensure-tenant-root.sql'
\quit
\endif

BEGIN;

-- FORCE RLS：先声明本租户上下文，否则既看不到已有 ROOT，也无法通过 WITH CHECK。
SET LOCAL app.current_tenant = :'tenant_id';

INSERT INTO orgauth_org.isolation_unit
    (isolation_unit_id, tenant_id, unit_code, unit_name,
     parent_unit_id, path, depth, is_root, is_active)
SELECT
    'IU-ROOT-' || CASE
        WHEN length(:'tenant_id') <= 24 THEN :'tenant_id'
        ELSE substr(md5(:'tenant_id'), 1, 24)
    END,
    :'tenant_id',
    'ROOT',
    '隔离根单元',
    NULL,
    'ROOT'::ltree,
    1,
    TRUE,
    TRUE
WHERE NOT EXISTS (
        SELECT 1
          FROM orgauth_org.isolation_unit u
         WHERE u.tenant_id = :'tenant_id'
           AND u.is_root
      )
ON CONFLICT DO NOTHING;

-- 输出结果供执行人留档：ROOT 必须恰为 1 个。
SELECT
    :'tenant_id' AS tenant_id,
    count(*) FILTER (WHERE u.is_root) AS root_units,
    CASE WHEN count(*) FILTER (WHERE u.is_root) = 1
         THEN 'OK'
         ELSE 'FAIL'
    END AS result
  FROM orgauth_org.isolation_unit u
 WHERE u.tenant_id = :'tenant_id';

COMMIT;
