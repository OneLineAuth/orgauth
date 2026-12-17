-- =============================================================================
-- 四步编排 · RAG 检索 · 验收夹具（**不入迁移**，只用于本地/CI 验收）
--
-- schema orgauth_ai_demo.doc_chunk：模拟"文档分块 + 确定性相似度分数"。
-- score 是替身 embedding 相似度（本版没有真模型，见提示词 §九-1）。
--
-- ⚠️ 数据形状是这张表的全部意义（契约 §9.3-一 / R1）：
--   前三条（score 最高 0.99/0.98/0.97）**全部无权**（org_path 在 OU_B 子树），
--   有权文档（OU_A 子树）分数只有 0.50/0.40/0.30。
--   正确实现：k=2 且过滤 OU_A 时，WHERE 先过滤 → 再 ORDER BY → 再 LIMIT，
--             命中 OU_A 的两条（0.50 / 0.40）。
--   错误实现（先取 TopK=2 再内存过滤）：TopK 被三条无权占满 → 过滤后 **0 条**。
--   同一份数据上 2 vs 0，这就是 R1 的唯一价值。
-- =============================================================================

CREATE SCHEMA IF NOT EXISTS orgauth_ai_demo;

DROP TABLE IF EXISTS orgauth_ai_demo.doc_chunk;

CREATE TABLE orgauth_ai_demo.doc_chunk (
    id       BIGINT PRIMARY KEY,
    doc_id   TEXT NOT NULL,
    org_path TEXT NOT NULL,
    title    TEXT NOT NULL,
    content  TEXT NOT NULL,
    score    DOUBLE PRECISION NOT NULL
);

INSERT INTO orgauth_ai_demo.doc_chunk (id, doc_id, org_path, title, content, score) VALUES
    -- 前三条：分数最高、但都在 OU_B 子树（对 OU_A 的读者无权）
    (1, 'DOC-B-1', 'OU_ROOT.OU_B',       '华南结算流程（机密）', '华南事业部的结算与开票细则……', 0.99),
    (2, 'DOC-B-2', 'OU_ROOT.OU_B.OU_B1', '广州仓配指引（机密）', '广州仓的配货与退货处理……',     0.98),
    (3, 'DOC-B-3', 'OU_ROOT.OU_B',       '华南价格表（机密）',   '华南区客户价格与折扣……',       0.97),
    -- 有权文档（OU_A 子树），分数低但在过滤后应当被召回
    (4, 'DOC-A-1', 'OU_ROOT.OU_A',       '华东结算流程',         '华东事业部的结算与开票细则……', 0.50),
    (5, 'DOC-A-2', 'OU_ROOT.OU_A.OU_A1', '上海仓配指引',         '上海仓的配货与退货处理……',     0.40),
    -- 字面百分号：兼验 §9.2 的通配符规则（不是通配符，是一个真实部门编码）
    (6, 'DOC-A-PCT', 'OU_ROOT.OU_A%',    '华东特殊编码说明',     '编码中含百分号的特殊部门……',   0.30);

SELECT doc_id, org_path, score FROM orgauth_ai_demo.doc_chunk ORDER BY score DESC, id;
