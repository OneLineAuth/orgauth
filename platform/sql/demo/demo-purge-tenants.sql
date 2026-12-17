-- =============================================================================
-- OrgAuth· 演示库测试租户残留清理
-- 文件：platform/sql/demo/demo-purge-tenants.sql
--
-- 目的
--   演示库 orgauth 里长期积累了大量测试/压测租户（T-PERF、T-ACME、T001/T002、
--   以及约 70 个 T<十六进制> 单次测试残留）。它们污染运维指标（“78 个租户”）、
--   拖慢监控扫描，且发布演示环境时不应存在。
--   本脚本只保留白名单租户，删除其余租户在全部 orgauth_* schema、全部含
--   tenant_id 列的表中的行。
--
-- 白名单（硬编码，见下方 _ts_keep；改这里必须同步 demo-clean-logs.sql）
--   T-DEMO   演示数据租户（示例集团，30 组织 / 14 人 / 2 集合 / 4 角色）
--   T-SYSTEM 平台系统租户（种子/系统数据）
--   除这两个外，任何租户都会被删除。**绝不能**把白名单写成可配置参数后误传空值。
--
-- 执行身份
--   必须超级用户（如 postgres）。原因：
--     1) 所有业务表 ENABLE + FORCE ROW LEVEL SECURITY，应用角色看不到/删不掉别租户；
--     2) D9 门禁已回收业务表的 DELETE/TRUNCATE，不得为清理而补权限；
--     3) 下面用 session_replication_role = replica 关闭外键/触发器，该参数仅超级用户可设。
--   脚本开头会校验 rolsuper，非超级用户直接报错退出。
--
-- 删除顺序策略（二选一，这里选 B 并说明原因）
--   A. 按依赖顺序先子表后主表：需要维护 60+ 张表的拓扑，V25/V27/V29 等迁移一加表
--      就可能漏删或被外键挡住，长期不可维护。
--   B. SET LOCAL session_replication_role = replica：在**同一个事务**内关闭外键
--      RI 触发器与用户触发器，删除全部目标表；COMMIT 时 SET LOCAL 自动恢复 origin。
--      本脚本覆盖了所有含 tenant_id 的表，另外两张全局表（module_registry、
--      schema_migration）不含租户行，因此不会留下跨租户孤儿。
--      选择 B 的代价：事务内不做外键校验，若未来新增“无 tenant_id 但引用租户数据”
--      的子表，会被下面的“跳过表”清单暴露出来，必须人工补规则后再清理。
--      注意：不是 SET session_replication_role（会话级），而是 SET LOCAL，异常回滚
--      或连接断开都会自动恢复，不会把 replica 泄漏给后续会话。
--
-- 干跑 / 执行
--   不带确认参数：只读盘点，打印将删除的租户清单 + 行数合计 + 无 tenant_id 的
--                 跳过表 + 当前库大小，不做任何 DELETE。
--   带确认参数  ：先打印同样的盘点，再执行删除，最后打印剩余租户、各表行数、库大小。
--
--   干跑：
--     psql -h 127.0.0.1 -p 5432 -U postgres -d orgauth \
--          -X -v ON_ERROR_STOP=1 -f platform/sql/demo/demo-purge-tenants.sql
--   执行：
--     psql -h 127.0.0.1 -p 5432 -U postgres -d orgauth \
--          -X -v ON_ERROR_STOP=1 -v confirm=I_UNDERSTAND \
--          -f platform/sql/demo/demo-purge-tenants.sql
--
-- 幂等
--   第一次执行删除 N 个租户；第二次执行候选清单为空，DELETE 0 行，不报错。
--   临时表只在当前会话存在，退出即消失。
-- =============================================================================

\set ON_ERROR_STOP on
\pset pager off
SET client_encoding = 'UTF8';
SET client_min_messages = warning;

\echo ''
\echo '############################################################'
\echo '# OrgAuth演示库 · 测试租户残留清理'
\echo '# 白名单（永不删除）：T-DEMO / T-SYSTEM'
\echo '############################################################'

-- ---------------------------------------------------------------------------
-- 0. 安全闸：必须超级用户
-- ---------------------------------------------------------------------------
DO $guard$
DECLARE
    v_super boolean;
BEGIN
    SELECT r.rolsuper INTO v_super FROM pg_roles r WHERE r.rolname = current_user;
    IF v_super IS NOT TRUE THEN
        RAISE EXCEPTION
            '拒绝执行：当前用户 % 不是超级用户。本脚本需要 SET session_replication_role=replica 并绕过 FORCE RLS，必须以 postgres 等超级用户执行；不得为清理给应用角色补 DELETE 权限。',
            current_user;
    END IF;
END
$guard$;

-- 防止两个人同时清库（会话级 advisory lock；退出/报错自动释放）
DO $lock$
BEGIN
    PERFORM pg_advisory_lock(hashtext('orgauth.demo.purge_tenants'));
END
$lock$;

-- ---------------------------------------------------------------------------
-- 1. 盘点：目标表 / 白名单 / 待删租户 / 跳过表
-- ---------------------------------------------------------------------------
DROP TABLE IF EXISTS _ts_keep;
CREATE TEMP TABLE _ts_keep (tenant_id text PRIMARY KEY);
INSERT INTO _ts_keep (tenant_id) VALUES ('T-DEMO'), ('T-SYSTEM');
-- ↑ 白名单硬编码：只保留这两个。不要改成 psql 变量，避免空值/拼写错误误删演示数据。

-- 1.1 所有 orgauth_* schema 下、有 tenant_id 列的表（分区只取根表，避免重复删除）
DROP TABLE IF EXISTS _ts_tables;
CREATE TEMP TABLE _ts_tables AS
SELECT n.nspname AS schema_name,
       c.relname AS table_name
  FROM pg_class c
  JOIN pg_namespace n ON n.oid = c.relnamespace
 WHERE n.nspname LIKE 'orgauth\_%' ESCAPE '\'
   AND c.relkind IN ('r', 'p')
   AND NOT c.relispartition
   AND EXISTS (
        SELECT 1
          FROM pg_attribute a
         WHERE a.attrelid = c.oid
           AND a.attname = 'tenant_id'
           AND a.attnum > 0
           AND NOT a.attisdropped)
 ORDER BY n.nspname, c.relname;

-- 1.2 无 tenant_id 的表：不认识就跳过，并显式列出（不猜列名，不 blind delete）
DROP TABLE IF EXISTS _ts_skipped;
CREATE TEMP TABLE _ts_skipped AS
SELECT n.nspname AS schema_name,
       c.relname AS table_name,
       c.relkind AS relkind
  FROM pg_class c
  JOIN pg_namespace n ON n.oid = c.relnamespace
 WHERE n.nspname LIKE 'orgauth\_%' ESCAPE '\'
   AND c.relkind IN ('r', 'p')
   AND NOT c.relispartition
   AND NOT EXISTS (
        SELECT 1
          FROM pg_attribute a
         WHERE a.attrelid = c.oid
           AND a.attname = 'tenant_id'
           AND a.attnum > 0
           AND NOT a.attisdropped)
 ORDER BY n.nspname, c.relname;

-- 1.3 全库租户集合 + 每租户行数合计（动态遍历 1.1 的表）
DROP TABLE IF EXISTS _ts_tenants;
CREATE TEMP TABLE _ts_tenants (tenant_id text PRIMARY KEY);

DO $collect$
DECLARE
    r record;
BEGIN
    FOR r IN SELECT schema_name, table_name FROM _ts_tables ORDER BY 1, 2 LOOP
        EXECUTE format(
            'INSERT INTO _ts_tenants (tenant_id)
             SELECT DISTINCT tenant_id::text
               FROM %I.%I
              WHERE tenant_id IS NOT NULL
             ON CONFLICT (tenant_id) DO NOTHING',
            r.schema_name, r.table_name);
    END LOOP;
END
$collect$;

DROP TABLE IF EXISTS _ts_tenant_rows;
CREATE TEMP TABLE _ts_tenant_rows (
    tenant_id text PRIMARY KEY,
    row_count bigint NOT NULL DEFAULT 0
);
INSERT INTO _ts_tenant_rows (tenant_id) SELECT tenant_id FROM _ts_tenants;

DO $count$
DECLARE
    r record;
BEGIN
    FOR r IN SELECT schema_name, table_name FROM _ts_tables ORDER BY 1, 2 LOOP
        EXECUTE format(
            'UPDATE _ts_tenant_rows t
                SET row_count = t.row_count + s.n
               FROM (SELECT tenant_id::text AS tid, count(*) AS n
                       FROM %I.%I
                      WHERE tenant_id IS NOT NULL
                      GROUP BY tenant_id) s
              WHERE t.tenant_id = s.tid',
            r.schema_name, r.table_name);
    END LOOP;
END
$count$;

-- 1.4 待删集合 = 全部租户 - 白名单（单独落表，DELETE 只认这张表）
DROP TABLE IF EXISTS _ts_purge_tenants;
CREATE TEMP TABLE _ts_purge_tenants (tenant_id text PRIMARY KEY);
INSERT INTO _ts_purge_tenants (tenant_id)
SELECT tenant_id FROM _ts_tenants
 WHERE tenant_id NOT IN (SELECT tenant_id FROM _ts_keep);

-- 防御性断言：白名单绝不能进入待删集合
DO $whitelist_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM _ts_purge_tenants
                WHERE tenant_id IN ('T-DEMO', 'T-SYSTEM')) THEN
        RAISE EXCEPTION '内部错误：白名单租户进入待删集合，已中止';
    END IF;
END
$whitelist_guard$;

\echo ''
\echo '==================== 将删除的租户（白名单之外） ===================='
SELECT tr.tenant_id AS "租户",
       tr.row_count AS "行数合计"
  FROM _ts_tenant_rows tr
  JOIN _ts_purge_tenants p ON p.tenant_id = tr.tenant_id
 ORDER BY tr.row_count DESC, tr.tenant_id;

SELECT count(*)                       AS "待删除租户数",
       coalesce(sum(tr.row_count), 0) AS "待删除行数合计"
  FROM _ts_tenant_rows tr
  JOIN _ts_purge_tenants p ON p.tenant_id = tr.tenant_id;

\echo ''
\echo '==================== 跳过：无 tenant_id 的表（不删） ===================='
SELECT schema_name AS "schema",
       table_name  AS "表名",
       CASE relkind WHEN 'p' THEN 'partitioned' ELSE 'table' END AS "类型"
  FROM _ts_skipped
 ORDER BY 1, 2;
SELECT count(*) AS "跳过表数" FROM _ts_skipped;

SELECT count(*) AS "有 tenant_id 的目标表数" FROM _ts_tables;
SELECT pg_size_pretty(pg_database_size(current_database())) AS "清理前库大小",
       pg_database_size(current_database())                   AS "清理前字节";

-- ---------------------------------------------------------------------------
-- 2. 确认开关：只有 -v confirm=I_UNDERSTAND 才删除
-- ---------------------------------------------------------------------------
\if :{?confirm}
SELECT CASE WHEN :'confirm' = 'I_UNDERSTAND' THEN 'true' ELSE 'false' END AS orgauth_purge_ok \gset
\else
\set orgauth_purge_ok false
\endif

\if :orgauth_purge_ok
\echo ''
\echo '==================== 已确认，开始删除 ===================='
\echo '  （同一事务内 SET LOCAL session_replication_role=replica，提交后自动恢复）'

BEGIN;
SET LOCAL session_replication_role = replica;

DROP TABLE IF EXISTS _ts_summary;
CREATE TEMP TABLE _ts_summary (
    deleted_tables bigint NOT NULL DEFAULT 0,
    deleted_rows   bigint NOT NULL DEFAULT 0
);
INSERT INTO _ts_summary DEFAULT VALUES;

DO $purge$
DECLARE
    r record;
    v_rows bigint;
    v_tables bigint := 0;
    v_total  bigint := 0;
BEGIN
    -- core.tenant 最后删，日志更直观；replica 模式下顺序不影响外键
    FOR r IN
        SELECT schema_name, table_name
          FROM _ts_tables
         ORDER BY (schema_name = 'orgauth_core' AND table_name = 'tenant'),
                  schema_name, table_name
    LOOP
        EXECUTE format(
            'DELETE FROM %I.%I
              WHERE tenant_id IN (SELECT tenant_id FROM _ts_purge_tenants)
                AND tenant_id NOT IN (''T-DEMO'', ''T-SYSTEM'')',
            r.schema_name, r.table_name);
        GET DIAGNOSTICS v_rows = ROW_COUNT;
        v_tables := v_tables + 1;
        v_total  := v_total + v_rows;
        RAISE NOTICE '  % / %: 删除 % 行', r.schema_name, r.table_name, v_rows;
    END LOOP;

    UPDATE _ts_summary
       SET deleted_tables = v_tables,
           deleted_rows   = v_total;
    RAISE NOTICE '  ---- 合计：% 张表，% 行', v_tables, v_total;
END
$purge$;

COMMIT;

SELECT deleted_tables AS "已删除表数",
       deleted_rows   AS "已删除行数"
  FROM _ts_summary;

\else
\echo ''
\echo '==================== 干跑模式（未删除任何行） ===================='
\echo '  重新执行并加：-v confirm=I_UNDERSTAND'
\echo '  本模式只做 SELECT / count，不执行 DELETE。'
\endif

-- ---------------------------------------------------------------------------
-- 3. 执行后报告：剩余租户 / 各表行数 / 库大小
--    （干跑时以下为“当前状态”，未变更）
-- ---------------------------------------------------------------------------
TRUNCATE _ts_tenants;
TRUNCATE _ts_tenant_rows;

DO $recollect$
DECLARE
    r record;
BEGIN
    FOR r IN SELECT schema_name, table_name FROM _ts_tables ORDER BY 1, 2 LOOP
        EXECUTE format(
            'INSERT INTO _ts_tenants (tenant_id)
             SELECT DISTINCT tenant_id::text
               FROM %I.%I
              WHERE tenant_id IS NOT NULL
             ON CONFLICT (tenant_id) DO NOTHING',
            r.schema_name, r.table_name);
        EXECUTE format(
            'INSERT INTO _ts_tenant_rows (tenant_id, row_count)
             SELECT tenant_id::text, count(*)
               FROM %I.%I
              WHERE tenant_id IS NOT NULL
              GROUP BY tenant_id
             ON CONFLICT (tenant_id) DO UPDATE
                SET row_count = _ts_tenant_rows.row_count + EXCLUDED.row_count',
            r.schema_name, r.table_name);
    END LOOP;
END
$recollect$;

\echo ''
\if :orgauth_purge_ok
\echo '==================== 剩余租户（应只有 T-DEMO / T-SYSTEM） ===================='
\else
\echo '==================== 当前租户（干跑未变更；执行后将只剩白名单） ===================='
\endif
SELECT tr.tenant_id AS "租户",
       tr.row_count AS "行数合计"
  FROM _ts_tenant_rows tr
 ORDER BY tr.tenant_id;

SELECT count(*) AS "当前租户数",
       coalesce(sum(row_count), 0) AS "当前行数合计"
  FROM _ts_tenant_rows;

-- 白名单完整性：任何非白名单租户都会在这里计数 > 0，便于 CI/人工一眼判断
SELECT count(*) AS "非白名单租户数"
  FROM _ts_tenant_rows
 WHERE tenant_id NOT IN (SELECT tenant_id FROM _ts_keep);

\echo ''
\echo '==================== 各表行数 ===================='
DROP TABLE IF EXISTS _ts_table_rows;
CREATE TEMP TABLE _ts_table_rows (
    schema_name text,
    table_name text,
    row_count bigint
);

DO $tablecount$
DECLARE
    r record;
    v_n bigint;
BEGIN
    FOR r IN SELECT schema_name, table_name FROM _ts_tables ORDER BY 1, 2 LOOP
        EXECUTE format('SELECT count(*) FROM %I.%I', r.schema_name, r.table_name)
           INTO v_n;
        INSERT INTO _ts_table_rows VALUES (r.schema_name, r.table_name, v_n);
    END LOOP;
END
$tablecount$;

SELECT schema_name AS "schema",
       table_name  AS "表名",
       row_count   AS "行数"
  FROM _ts_table_rows
 ORDER BY 1, 2;

\echo ''
SELECT current_database() AS "数据库",
       pg_size_pretty(pg_database_size(current_database())) AS "库大小",
       pg_database_size(current_database()) AS "字节";

DO $unlock$
BEGIN
    PERFORM pg_advisory_unlock(hashtext('orgauth.demo.purge_tenants'));
END
$unlock$;

\echo ''
\if :orgauth_purge_ok
\echo '完成：测试租户残留已清理。'
\else
\echo '完成：干跑结束，未做任何变更。'
\endif
