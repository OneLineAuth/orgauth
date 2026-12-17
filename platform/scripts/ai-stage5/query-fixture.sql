-- =============================================================================
-- 四步编排 · 问数 SDK · 验收夹具（**不入迁移**，只用于本地/CI 验收）
--
-- 独立 schema orgauth_ai_demo + 一张扁平表 org_flat，模拟"组织路径平铺视图"。
--
-- 为什么要这些行（Q1–Q8 各自依赖它们）：
--   · OU_A 子树 3 行（OU_A / OU_A1 / OU_A2）→ Q1 正常过滤、Q5 先过滤后分页
--   · OU_B 子树 2 行（OU_B / OU_B1）        → Q2 另一棵子树、Q6 边界
--   · 1 行 org_path = 'OU_ROOT.OU_A%'（字面百分号）→ **Q4：UNDER 必须不把它当通配符**
--     （若翻译层用了 LIKE，这一行会让 "OU_A%" 匹配到整个 OU_A 子树之外）
--   · phone 列用于 Q7：MASKED 必须在 SQL 内掩码
-- =============================================================================

CREATE SCHEMA IF NOT EXISTS orgauth_ai_demo;

DROP TABLE IF EXISTS orgauth_ai_demo.org_flat;

CREATE TABLE orgauth_ai_demo.org_flat (
    org_id   TEXT NOT NULL PRIMARY KEY,
    org_path TEXT NOT NULL,
    name     TEXT NOT NULL,
    phone    TEXT NULL
);

INSERT INTO orgauth_ai_demo.org_flat (org_id, org_path, name, phone) VALUES
    ('OU_ROOT',      'OU_ROOT',            '集团',        '13800000000'),
    ('OU_A',         'OU_ROOT.OU_A',       '华东事业部',  '13800000001'),
    ('OU_A1',        'OU_ROOT.OU_A.OU_A1', '华东-上海',   '13800000002'),
    ('OU_A2',        'OU_ROOT.OU_A.OU_A2', '华东-杭州',   '13800000003'),
    ('OU_B',         'OU_ROOT.OU_B',       '华南事业部',  '13800000004'),
    ('OU_B1',        'OU_ROOT.OU_B.OU_B1', '华南-广州',   '13800000005'),
    -- 字面百分号：Q4 的关键行（不是通配符，是一个真实的部门编码）
    ('OU_A_PCT',     'OU_ROOT.OU_A%',      '华东-特殊编码', '13800000006');

-- OU_B1 不是 OU_A 的子节点，但它的 org_path 以 'OU_ROOT.OU_A' 为前缀吗？不是。
-- 这一行用来防"只按前缀字符串匹配"的实现：'OU_ROOT.OU_A%' 以 'OU_ROOT.OU_A' 开头，
-- 但它不是 OU_A 的子节点（缺 '.' 分隔）——UNDER 的 `|| '.'` 正是为它准备的。

SELECT 'org_flat_total' AS item, count(*)::text AS n FROM orgauth_ai_demo.org_flat
UNION ALL
SELECT 'ou_a_subtree', count(*)::text FROM orgauth_ai_demo.org_flat
 WHERE org_path = 'OU_ROOT.OU_A' OR starts_with(org_path, 'OU_ROOT.OU_A' || '.')
UNION ALL
SELECT 'ou_b_subtree', count(*)::text FROM orgauth_ai_demo.org_flat
 WHERE org_path = 'OU_ROOT.OU_B' OR starts_with(org_path, 'OU_ROOT.OU_B' || '.')
UNION ALL
SELECT 'literal_pct', count(*)::text FROM orgauth_ai_demo.org_flat
 WHERE org_path = 'OU_ROOT.OU_A%';
