-- =============================================================================
-- 树完整性校验（MOVE 执行的安全网）
--
-- 为什么需要它：
--   MOVE 要把整棵子树的 ltree path 与 depth 重算。写错了**不会报错**——
--   接口照常返回 200，只是"某部门的下级"查询结果开始变得莫名其妙。
--   这类问题往往过了几个月才被发现，那时已经不知道是哪次操作弄坏的。
--
-- 用法：
--   1. 任何 MOVE 测试**之前**先跑一次，记下基线
--   2. MOVE 执行后再跑，逐项比对
--   3. CI 里每个 build 跑一次（全部必须返回 0 行）
--
-- 全部查询都应返回 0 行。任何一行非空都说明树已损坏。
-- =============================================================================

\echo '=== 树完整性校验（每项都应返回 0 行）==='

\echo '--- H1: path 的末尾 label 必须等于 child_id ---'
-- ltree 的 label 用 org_unit_id（ADR-009）。拼接错位时这条会命中。
SELECT h.hierarchy_id,
       h.child_id,
       h.path::text,
       subpath(h.path, nlevel(h.path) - 1, 1)::text AS path_tail
FROM orgauth_org.org_hierarchy h
WHERE h.transaction_to = 'infinity'::timestamptz
  AND subpath(h.path, nlevel(h.path) - 1, 1)::text <> h.child_id;

\echo '--- H2: depth 必须等于 nlevel(path) ---'
-- 最容易被漏改的一项：path 改了、depth 忘了改，层级渲染会错乱。
SELECT h.hierarchy_id, h.child_id, h.depth, nlevel(h.path) AS path_level
FROM orgauth_org.org_hierarchy h
WHERE h.transaction_to = 'infinity'::timestamptz
  AND h.depth <> nlevel(h.path);

\echo '--- H3: 同一视图下不允许 path 重复 ---'
-- 出现两条同 path 的当前行 = 树上同一位置挂了两个节点。
SELECT h.tenant_id, h.view_id, h.path::text, count(*) AS dup_count
FROM orgauth_org.org_hierarchy h
WHERE h.transaction_to = 'infinity'::timestamptz
GROUP BY h.tenant_id, h.view_id, h.path
HAVING count(*) > 1;

\echo '--- H4: 非根节点的父节点必须存在且在同一视图内 ---'
-- 搬迁时只改子节点忘记改父子关系，会留下这种"断链"的行。
SELECT c.hierarchy_id, c.child_id, c.parent_id
FROM orgauth_org.org_hierarchy c
WHERE c.transaction_to = 'infinity'::timestamptz
  AND c.parent_id IS NOT NULL
  AND NOT EXISTS (
      SELECT 1 FROM orgauth_org.org_hierarchy p
      WHERE p.transaction_to = 'infinity'::timestamptz
        AND p.tenant_id = c.tenant_id
        AND p.view_id = c.view_id
        AND p.child_id = c.parent_id
  );

\echo '--- H5: 子节点的 path 必须以父节点的 path + "." 开头 ---'
-- H1/H2 都通过但父子关系错位时，只有这条能抓到。
SELECT c.hierarchy_id, c.child_id, c.path::text AS child_path,
       p.path::text AS parent_path
FROM orgauth_org.org_hierarchy c
JOIN orgauth_org.org_hierarchy p
  ON p.tenant_id = c.tenant_id
 AND p.view_id = c.view_id
 AND p.child_id = c.parent_id
 AND p.transaction_to = 'infinity'::timestamptz
WHERE c.transaction_to = 'infinity'::timestamptz
  AND c.parent_id IS NOT NULL
  AND NOT (c.path <@ p.path);

\echo '=== 校验结束（以上每段都应为 0 行）==='
