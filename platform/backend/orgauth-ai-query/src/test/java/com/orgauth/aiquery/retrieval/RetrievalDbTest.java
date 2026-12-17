package com.orgauth.aiquery.retrieval;

import com.orgauth.aiquery.FieldPolicyProjector;
import com.orgauth.aiquery.RowFilterSqlTranslator;
import com.orgauth.aiquery.SqlTranslationException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RAG 检索真库验收（R1–R7，契约 §9.3）。
 *
 * <p><b>R1 是这一阶段唯一的硬证据</b>：同一份数据上，正确实现（WHERE → ORDER BY → LIMIT）
 * 与错误实现（先 TopK 再内存过滤）给出 <b>2 vs 0</b>。数据形状见
 * {@code platform/scripts/ai-stage5/retrieval-fixture.sql}：前三条分数最高但全无权。</p>
 *
 * <p>启用：{@code -Dquery.it.url=... -Dquery.it.user=... -Dquery.it.password=...}</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "query.it.url", matches = ".+")
class RetrievalDbTest {

    private static final Map<String, String> COLUMNS = Map.of(
            "doc_id", "doc_id",
            "title", "title",
            "content", "content",
            "org_path", "org_path");

    private static final String VIEW = "kb.chunk";

    private Connection connection;
    private RowFilterSqlTranslator translator;
    private FieldPolicyProjector projector;
    private Ranker ranker;

    @BeforeAll
    void setUp() throws Exception {
        connection = DriverManager.getConnection(
                System.getProperty("query.it.url"),
                System.getProperty("query.it.user", "postgres"),
                System.getProperty("query.it.password", ""));
        try (Statement st = connection.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS orgauth_ai_demo");
            st.execute("DROP TABLE IF EXISTS orgauth_ai_demo.doc_chunk");
            st.execute("""
                    CREATE TABLE orgauth_ai_demo.doc_chunk (
                        id BIGINT PRIMARY KEY, doc_id TEXT NOT NULL, org_path TEXT NOT NULL,
                        title TEXT NOT NULL, content TEXT NOT NULL, score DOUBLE PRECISION NOT NULL)
                    """);
            // 与 retrieval-fixture.sql 完全一致的行（前三条无权、分数最高）
            st.execute("""
                    INSERT INTO orgauth_ai_demo.doc_chunk (id, doc_id, org_path, title, content, score) VALUES
                     (1,'DOC-B-1','OU_ROOT.OU_B','华南结算流程（机密）','华南事业部的结算与开票细则……',0.99),
                     (2,'DOC-B-2','OU_ROOT.OU_B.OU_B1','广州仓配指引（机密）','广州仓的配货与退货处理……',0.98),
                     (3,'DOC-B-3','OU_ROOT.OU_B','华南价格表（机密）','华南区客户价格与折扣……',0.97),
                     (4,'DOC-A-1','OU_ROOT.OU_A','华东结算流程','华东事业部的结算与开票细则……',0.50),
                     (5,'DOC-A-2','OU_ROOT.OU_A.OU_A1','上海仓配指引','上海仓的配货与退货处理……',0.40),
                     (6,'DOC-A-PCT','OU_ROOT.OU_A%','华东特殊编码说明','编码中含百分号的特殊部门……',0.30)
                    """);
        }
        translator = new RowFilterSqlTranslator(COLUMNS);
        projector = new FieldPolicyProjector(COLUMNS);
        ranker = new DemoScoreRanker(Map.of(VIEW, "orgauth_ai_demo.doc_chunk"));
    }

    @AfterAll
    void tearDown() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    private FieldPolicyProjector.Policy visibleAll() {
        return new FieldPolicyProjector.Policy(List.of(
                new FieldPolicyProjector.Rule("doc_id", "VISIBLE"),
                new FieldPolicyProjector.Rule("title", "VISIBLE"),
                new FieldPolicyProjector.Rule("content", "VISIBLE")), "HIDDEN");
    }

    private Ranker.RankedQuery plan(String path, int limit, FieldPolicyProjector.Policy policy) {
        RowFilterSqlTranslator.Where where = translator.whereClause(List.of(
                new RowFilterSqlTranslator.Filter("org_path", "UNDER", path)));
        return ranker.plan(new Ranker.RetrievalRequest(VIEW, where, projector.project(policy), limit));
    }

    private List<Map<String, Object>> run(Ranker.RankedQuery query) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(query.sql())) {
            for (int i = 0; i < query.params().size(); i++) {
                ps.setObject(i + 1, query.params().get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (String field : query.fields()) {
                        row.put(field, rs.getObject(field));
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    @Test
    @DisplayName("R1【必过】k=2 + UNDER OU_A：前三条全无权，仍召回 OU_A 的两条（错误实现返回 0）")
    void r1FilterBeforeTopK() throws Exception {
        Ranker.RankedQuery query = plan("OU_ROOT.OU_A", 2, visibleAll());
        // 结构性证据：过滤、排序、截断在同一条语句里
        int where = query.sql().indexOf(" WHERE ");
        int orderBy = query.sql().indexOf(" ORDER BY ");
        int limit = query.sql().indexOf(" LIMIT ");
        assertTrue(where > 0 && where < orderBy && orderBy < limit, query.sql());

        List<Map<String, Object>> rows = run(query);
        assertEquals(2, rows.size(), "先 TopK 后过滤会返回 0 条");
        assertEquals(List.of("DOC-A-1", "DOC-A-2"),
                rows.stream().map(r -> String.valueOf(r.get("doc_id"))).toList());
    }

    @Test
    @DisplayName("R2 k=3 + UNDER OU_B：只回 B 子树三条（全部无权行），且回包无任何计数字段")
    void r2OnlyGrantedRows() throws Exception {
        List<Map<String, Object>> rows = run(plan("OU_ROOT.OU_B", 3, visibleAll()));
        // B 子树就是 R1 里那三条"分数最高但无权"的行；k=3 恰好取满
        assertEquals(3, rows.size());
        assertTrue(rows.stream().allMatch(r -> String.valueOf(r.get("doc_id")).startsWith("DOC-B")));
        // 回包结构里没有"共命中 N 条"之类：每行只有投影字段
        rows.forEach(r -> assertTrue(r.keySet().stream().noneMatch(k -> k.contains("total")
                || k.contains("count") || k.contains("hidden"))));
    }

    @Test
    @DisplayName("R3 title=HIDDEN：SQL 不含 title，结果里也没有 title 键")
    void r3HiddenTitleNotSelected() throws Exception {
        Ranker.RankedQuery query = plan("OU_ROOT.OU_A", 2, new FieldPolicyProjector.Policy(List.of(
                new FieldPolicyProjector.Rule("doc_id", "VISIBLE"),
                new FieldPolicyProjector.Rule("content", "VISIBLE"),
                new FieldPolicyProjector.Rule("title", "HIDDEN")), null));
        assertFalse(query.sql().contains("title"), query.sql());
        List<Map<String, Object>> rows = run(query);
        assertTrue(rows.stream().allMatch(r -> !r.containsKey("title")));
    }

    @Test
    @DisplayName("R4 content=MASKED：SQL 内掩码，结果是 '华东***' 形态")
    void r4MaskedInSql() throws Exception {
        Ranker.RankedQuery query = plan("OU_ROOT.OU_A", 1, new FieldPolicyProjector.Policy(List.of(
                new FieldPolicyProjector.Rule("doc_id", "VISIBLE"),
                new FieldPolicyProjector.Rule("content", "MASKED")), null));
        assertTrue(query.sql().contains("left(content::text, 2) || '***'"), query.sql());
        List<Map<String, Object>> rows = run(query);
        assertEquals("华东***", rows.get(0).get("content"));
    }

    @Test
    @DisplayName("R6 先过滤后分页：k=2 与 k=5 都只回 OU_A 子树的 2 条（B 的三条永远进不了结果）")
    void r6PaginationAfterFilter() throws Exception {
        // 字面 % 路径：只有那一条，证明通配符没被当通配符
        List<Map<String, Object>> pctRows = run(plan("OU_ROOT.OU_A%", 5, visibleAll()));
        assertEquals(1, pctRows.size(), "LIKE 会误命中整个 OU_A 子树");
        assertEquals("DOC-A-PCT", pctRows.get(0).get("doc_id"));

        // 分页在过滤之后：OU_A 子树只有 2 条，k=2 与 k=5 都必须是这 2 条；
        // 若"先 LIMIT 再过滤"，k=2 会先取到 DOC-B-1/B-2（无权）→ 过滤后 0 条。
        assertEquals(2, run(plan("OU_ROOT.OU_A", 2, visibleAll())).size());
        List<Map<String, Object>> all = run(plan("OU_ROOT.OU_A", 5, visibleAll()));
        assertEquals(2, all.size(), "OU_A 子树就 2 条（OU_A / OU_A.OU_A1）；OU_A% 不是它的子节点");
        assertTrue(all.stream().allMatch(r -> String.valueOf(r.get("doc_id")).startsWith("DOC-A")));
    }

    @Test
    @DisplayName("R7 未知 op：拒绝翻译（不静默忽略）")
    void r7UnknownOp() {
        SqlTranslationException e = assertThrows(SqlTranslationException.class, () ->
                translator.whereClause(List.of(
                        new RowFilterSqlTranslator.Filter("org_path", "IN", "OU_A"))));
        assertEquals("SQL_TRANSLATION_UNSUPPORTED", e.reason());
    }
}
