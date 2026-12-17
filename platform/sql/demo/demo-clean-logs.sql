-- =====================================================================
-- OrgAuth · 演示库瘦身：清空鉴权决策日志（保留最近 N 条）+ 测试租户盘点
-- ---------------------------------------------------------------------
-- 文件：platform/sql/demo/demo-clean-logs.sql
--
-- 为什么需要它
--   压测把演示库的 orgauth_authz.authz_decision_log 灌到了 833 万行
--   （2026-11-16/17 的 T-PERF 压测遗留），演示库因此 8.5GB。
--   demo-snapshot.ps1 的 CREATE DATABASE ... TEMPLATE 是**文件级整库复制**，
--   8.5GB 会被原样复制成模板 → 每晚重置都复制 8.5GB，磁盘与耗时都不合理。
--   演示只需要“最近若干条判定”给界面看，不需要压测流水。
--
-- 手段（为什么用 TRUNCATE 而不是 DELETE）
--   authz_decision_log 是**按月 RANGE 分区**表（分区键 created_at）。
--   最终只保留最近 200 行 = 要删掉 833 万行；DELETE 833 万行会写出海量死元组，
--   之后还必须 VACUUM FULL 重写整个 7GB 堆才能把空间还给操作系统（分钟级）。
--   这里改为**逐分区 TRUNCATE**（分区 relfilenode 直接删除，秒级、零死元组），
--   再把“最近 200 行”从临时表回填回父表（自动路由到对应分区）。
--   100% 保留行内容（整行复制，不改列、不改主键、不改索引）。
--
-- 权限（D9 门禁）
--   orgauth_authz.authz_decision_log 启用了 FORCE ROW LEVEL SECURITY，
--   且 D9 门禁已回收应用角色的 DELETE/TRUNCATE。本脚本**必须由超级用户执行**
--   （超级用户隐式 BYPASSRLS）。脚本开头硬校验 rolsuper，非超级用户直接报错退出；
--   **不要**为了跑它去给应用角色补 DELETE 权限（那会破坏 D9 门禁）。
--
-- 保留策略
--   ① 整分区数据全部早于 retention_days（默认 7 天）→ 整分区 TRUNCATE；
--   ② 其余分区：为达成“只保留最近 keep_rows 条”，同样按分区 TRUNCATE 后
--      回填保留集（等价于“DELETE 掉其余全部 + VACUUM FULL”，但快几个数量级）；
--   ③ 保留集按**租户白名单**取（默认 T-DEMO,T-SYSTEM，各 keep_rows 条）：
--      演示界面只会看演示租户的判定，压测租户 T-PERF 的 833 万条一律清掉；
--      若只按全局最新 200 条取，压测流水会挤掉演示流水（实测 200 条里 143 条是 T-PERF）。
--   ④ 结束前 ANALYZE，让优化器统计信息与新行数一致。
--   ⑤ 保留集优先级高于 7 天窗口：即使最新一条已超过 7 天，也保留这 N 条，
--      避免演示界面“判定日志”空空如也。
--
-- 幂等
--   可重复执行：第二次执行时保留集仍是同样 N 行，TRUNCATE 空分区 + 回填 N 行，
--   结果完全一致（行数不变、内容不变）。
--
-- 用法
--   psql -h 127.0.0.1 -p 5432 -U postgres -d orgauth \
--        -X -v ON_ERROR_STOP=1 -f platform/sql/demo/demo-clean-logs.sql
--   可选参数：
--     -v keep_rows=200               每个演示租户保留的行数（默认 200）
--     -v retention_days=7            整分区清空阈值（默认 7 天）
--     -v keep_tenants=T-DEMO,T-SYSTEM 保留日志的租户白名单（默认同为演示必需租户）
--
-- 注意
--   本脚本**只清理决策日志**；测试租户（T-PERF / T-ACME / T<hex> 等）
--   的业务数据只做**盘点列出**，不删除（需人工确认后另行处理）。
--   日志清理会顺带清掉这些测试租户的判定流水（它们正是 833 万行的来源），
--   但不会动它们的组织/人员/授权表。
-- =====================================================================

\set ON_ERROR_STOP on
\if :{?keep_rows}
\else
  \set keep_rows 200
\endif
\if :{?retention_days}
\else
  \set retention_days 7
\endif
\if :{?keep_tenants}
\else
  \set keep_tenants 'T-DEMO,T-SYSTEM'
\endif

-- 去掉 DROP ... IF EXISTS 的 NOTICE 噪声（不影响结果，避免调用方误判为错误）
SET client_min_messages = warning;

\pset pager off
\echo ''
\echo '############################################################'
\echo '# OrgAuth演示库清理 · authz_decision_log'
\echo '# 保留租户 :keep_tenants ；每个租户保留最近 :keep_rows 行'
\echo '# 整分区清空阈值 :retention_days 天'
\echo '############################################################'

-- ---------------------------------------------------------------------
-- 0. 门禁：必须超级用户；表必须存在
-- ---------------------------------------------------------------------
DO $guard$
DECLARE
    v_super boolean;
BEGIN
    SELECT r.rolsuper INTO v_super FROM pg_roles r WHERE r.rolname = current_user;
    IF v_super IS NOT TRUE THEN
        RAISE EXCEPTION
            '拒绝执行：当前用户 % 不是超级用户。authz_decision_log 启用了 FORCE RLS，且 D9 门禁回收了应用角色的 DELETE/TRUNCATE；本脚本必须以超级用户（如 postgres）执行，且不得为此修改权限。',
            current_user;
    END IF;
    IF to_regclass('orgauth_authz.authz_decision_log') IS NULL THEN
        RAISE EXCEPTION '找不到 orgauth_authz.authz_decision_log —— 是否连错库（应连演示库 orgauth）？';
    END IF;
END
$guard$;

-- 分区清单（临时视图，仅本会话）
DROP VIEW IF EXISTS _adl_part;
CREATE TEMP VIEW _adl_part AS
SELECT c.oid::regclass                     AS part_rel,
       n.nspname || '.' || c.relname       AS part,
       c.relname                          AS rel,
       pg_total_relation_size(c.oid)      AS bytes,
       pg_get_expr(c.relpartbound, c.oid) AS bound
  FROM pg_class c
  JOIN pg_namespace n ON n.oid = c.relnamespace
 WHERE n.nspname = 'orgauth_authz'
   AND c.relkind = 'r'
   AND c.relispartition
   AND c.relname LIKE 'authz_decision_log%';

-- 每个分区的行数 / 时间范围
DROP TABLE IF EXISTS _adl_cnt;
CREATE TEMP TABLE _adl_cnt (part text PRIMARY KEY, n bigint, mn timestamptz, mx timestamptz);
SELECT format('INSERT INTO _adl_cnt SELECT %L, count(*), min(created_at), max(created_at) FROM %s',
              p.part, p.part)
  FROM _adl_part p
\gexec

-- ---------------------------------------------------------------------
-- 1. 清理前快照
-- ---------------------------------------------------------------------
\echo ''
\echo '==================== 清理前 ===================='
SELECT c.part                                  AS "分区",
       c.n                                     AS "行数",
       pg_size_pretty(p.bytes)                 AS "分区总大小",
       c.mn                                    AS "最早",
       c.mx                                    AS "最新"
  FROM _adl_cnt c
  JOIN _adl_part p ON p.part = c.part
 ORDER BY c.part;

SELECT sum(c.n)                                AS "日志总行数",
       pg_size_pretty(sum(p.bytes))            AS "分区总大小",
       pg_size_pretty(pg_database_size(current_database())) AS "库大小"
  FROM _adl_cnt c
  JOIN _adl_part p ON p.part = c.part;

\echo '--- 清理前：按租户的日志行数（看清 833 万是谁写的） ---'
SELECT tenant_id                  AS "租户",
       count(*)                   AS "行数",
       min(created_at)::date      AS "最早",
       max(created_at)::date      AS "最新"
  FROM orgauth_authz.authz_decision_log
 GROUP BY tenant_id
 ORDER BY count(*) DESC;

-- ---------------------------------------------------------------------
-- 2. 清理（单事务：要么全成，要么全不动）
-- ---------------------------------------------------------------------
BEGIN;

-- 2.1 抓“保留集”：**按演示租户白名单**各取最近 keep_rows 行。
--     超级用户绕过 RLS；利用 idx_adl_tenant_time(tenant_id, created_at DESC) 索引，
--     每个租户只读 200 行，不需要全表排序。
DROP TABLE IF EXISTS _adl_keep;
CREATE TEMP TABLE _adl_keep (LIKE orgauth_authz.authz_decision_log INCLUDING DEFAULTS);

SELECT format(
           'INSERT INTO _adl_keep SELECT * FROM orgauth_authz.authz_decision_log WHERE tenant_id = %L ORDER BY created_at DESC, log_id DESC LIMIT %s',
           trim(t), :keep_rows)
  FROM unnest(string_to_array(:'keep_tenants', ',')) AS t
 WHERE trim(t) <> ''
\gexec

\echo ''
\echo '--- 保留集（逐租户保留最近 :keep_rows 行，全部字段原样保留） ---'
SELECT tenant_id          AS "租户",
       count(*)           AS "保留行数",
       min(created_at)    AS "最早",
       max(created_at)    AS "最新"
  FROM _adl_keep
 GROUP BY tenant_id
 ORDER BY tenant_id;
SELECT count(*) AS "保留行数合计" FROM _adl_keep;

-- 2.2 整分区数据都早于 retention 天 → 整分区 TRUNCATE（这是真正意义上的“清老分区”）
\echo ''
\echo '--- 整分区早于 :retention_days 天，直接 TRUNCATE ---'
SELECT format('TRUNCATE TABLE ONLY %s', c.part)
  FROM _adl_cnt c
 WHERE c.n > 0
   AND c.mx < (now() - make_interval(days => :retention_days))
 ORDER BY c.part
\gexec

-- 2.3 其余仍有数据的分区：为把总行数压到 keep_rows，同样按分区 TRUNCATE
--     （等价于 DELETE 其余行 + VACUUM FULL；TRUNCATE 零死元组、秒级完成）
\echo ''
\echo '--- 其余分区：TRUNCATE 后回填保留集（等价 DELETE+VACUUM FULL，但更快） ---'
SELECT format('TRUNCATE TABLE ONLY %s', c.part)
  FROM _adl_cnt c
 WHERE c.n > 0
   AND c.mx >= (now() - make_interval(days => :retention_days))
 ORDER BY c.part
\gexec

-- 2.4 回填保留集：写入父表，PG 自动按 created_at 路由到对应分区
INSERT INTO orgauth_authz.authz_decision_log
SELECT * FROM _adl_keep;

COMMIT;

-- 2.5 统计信息跟上新行数
ANALYZE orgauth_authz.authz_decision_log;

-- ---------------------------------------------------------------------
-- 3. 清理后快照
-- ---------------------------------------------------------------------
\echo ''
\echo '==================== 清理后 ===================='
-- 重新统计各分区行数
TRUNCATE TABLE _adl_cnt;
SELECT format('INSERT INTO _adl_cnt SELECT %L, count(*), min(created_at), max(created_at) FROM %s',
              p.part, p.part)
  FROM _adl_part p
\gexec

SELECT c.part                                  AS "分区",
       c.n                                     AS "行数",
       pg_size_pretty(p.bytes)                 AS "分区总大小",
       c.mn                                    AS "最早",
       c.mx                                    AS "最新"
  FROM _adl_cnt c
  JOIN _adl_part p ON p.part = c.part
 ORDER BY c.part;

SELECT coalesce(sum(c.n), 0)                   AS "日志总行数",
       pg_size_pretty(coalesce(sum(p.bytes), 0)) AS "分区总大小",
       pg_size_pretty(pg_database_size(current_database())) AS "库大小"
  FROM _adl_cnt c
  JOIN _adl_part p ON p.part = c.part;

\echo '--- 清理后：按租户 ---'
SELECT tenant_id                  AS "租户",
       count(*)                   AS "行数"
  FROM orgauth_authz.authz_decision_log
 GROUP BY tenant_id
 ORDER BY count(*) DESC;

-- ---------------------------------------------------------------------
-- 4. 测试租户盘点（只列不删 —— 清理决策需要人工确认）
-- ---------------------------------------------------------------------
\echo ''
\echo '==================== 租户盘点（只列不删） ===================='

DROP TABLE IF EXISTS _tenant_inv;
CREATE TEMP TABLE _tenant_inv (tbl text, tenant_id text, n bigint);

DO $inv$
DECLARE
    r record;
BEGIN
    FOR r IN
        SELECT n.nspname AS sch, c.relname AS rel
          FROM pg_class c
          JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname LIKE 'orgauth\_%'
           AND c.relkind IN ('r', 'p')
           AND NOT c.relispartition
           AND EXISTS (SELECT 1 FROM pg_attribute a
                        WHERE a.attrelid = c.oid
                          AND a.attname = 'tenant_id'
                          AND a.attnum > 0
                          AND NOT a.attisdropped)
         ORDER BY 1, 2
    LOOP
        EXECUTE format(
            'INSERT INTO _tenant_inv SELECT %L, tenant_id, count(*)::bigint FROM %I.%I GROUP BY tenant_id',
            r.sch || '.' || r.rel, r.sch, r.rel);
    END LOOP;
END
$inv$;

\echo '--- 全部非 T-DEMO / T-SYSTEM 租户（按行数降序；这些是压测/测试遗留，需人工确认后清理） ---'
SELECT tenant_id                                            AS "租户",
       sum(n)                                               AS "总行数",
       count(*) FILTER (WHERE n > 0)                         AS "涉及表数",
       (array_agg(tbl || '=' || n ORDER BY n DESC))[1:6]     AS "主要表"
  FROM _tenant_inv
 WHERE tenant_id NOT IN ('T-DEMO', 'T-SYSTEM')
 GROUP BY tenant_id
 ORDER BY sum(n) DESC, tenant_id;

\echo ''
\echo '--- T-DEMO / T-SYSTEM（演示必需，勿删） ---'
SELECT tenant_id                  AS "租户",
       sum(n)                     AS "总行数",
       count(*) FILTER (WHERE n > 0) AS "涉及表数"
  FROM _tenant_inv
 WHERE tenant_id IN ('T-DEMO', 'T-SYSTEM')
 GROUP BY tenant_id
 ORDER BY tenant_id;

\echo ''
\echo '--- 演示数据基线核对（期望 30 / 13 / 2） ---'
SELECT (SELECT count(*) FROM orgauth_org.org_unit
         WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity') AS "组织节点",
       (SELECT count(*) FROM orgauth_core.party
         WHERE tenant_id = 'T-DEMO')                                AS "人员",
       (SELECT count(*) FROM orgauth_authz.authz_collection
         WHERE tenant_id = 'T-DEMO')                                AS "集合";

\echo ''
\echo '[OK] 决策日志清理完成；测试租户仅列出，未删除。'
\echo '     如需删除测试租户，请先人工确认清单，再按租户逐表清理（不要在演示环境外执行本脚本）。'
