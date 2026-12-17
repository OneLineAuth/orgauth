package com.orgauth.aiquery;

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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 问数 SDK 的真库验收（Q1–Q8，契约 §9.2）。
 *
 * <p><b>为什么必须有真库</b>：单测只能证明"SQL 文本里没有 LIKE、值只作参数"；
 * 但 {@code UNDER} 的语义（含 {@code %} 的字面值不能被当通配符）、
 * "先过滤后分页"（LIMIT 不会先截断再过滤）、MASKED 是否真的在 SQL 内算出——
 * 这些只有数据库能给答案。</p>
 *
 * <p>数据集与 {@code platform/scripts/ai-stage5/query-fixture.sql} 一致（同一批行），
 * 本类自行建表以便 CI 单跑，不依赖外部脚本。</p>
 *
 * <p>启用方式：{@code -Dquery.it.url=jdbc:postgresql://127.0.0.1:5432/orgauth_q -Dquery.it.user=postgres -Dquery.it.password=...}</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "query.it.url", matches = ".+")
class QueryRunnerDbTest {

    private static final Map<String, String> COLUMNS = Map.of(
            "org_path", "org_path",
            "org_id", "org_id",
            "name", "name",
            "phone", "phone");

    private Connection connection;
    private QueryRunner runner;

    @BeforeAll
    void setUp() throws Exception {
        connection = DriverManager.getConnection(
                System.getProperty("query.it.url"),
                System.getProperty("query.it.user", "postgres"),
                System.getProperty("query.it.password", ""));
        try (Statement st = connection.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS orgauth_ai_demo");
            st.execute("DROP TABLE IF EXISTS orgauth_ai_demo.org_flat");
            st.execute("""
                    CREATE TABLE orgauth_ai_demo.org_flat (
                        org_id TEXT PRIMARY KEY, org_path TEXT NOT NULL,
                        name TEXT NOT NULL, phone TEXT NULL)
                    """);
            st.execute("""
                    INSERT INTO orgauth_ai_demo.org_flat (org_id, org_path, name, phone) VALUES
                     ('OU_ROOT','OU_ROOT','集团','13800000000'),
                     ('OU_A','OU_ROOT.OU_A','华东事业部','13800000001'),
                     ('OU_A1','OU_ROOT.OU_A.OU_A1','华东-上海','13800000002'),
                     ('OU_A2','OU_ROOT.OU_A.OU_A2','华东-杭州','13800000003'),
                     ('OU_B','OU_ROOT.OU_B','华南事业部','13800000004'),
                     ('OU_B1','OU_ROOT.OU_B.OU_B1','华南-广州','13800000005'),
                     ('OU_A_PCT','OU_ROOT.OU_A%','华东-特殊编码','13800000006')
                    """);
        }
        runner = new QueryRunner(new RowFilterSqlTranslator(COLUMNS),
                new FieldPolicyProjector(COLUMNS));
    }

    @AfterAll
    void tearDown() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    private FieldPolicyProjector.Policy visible() {
        return new FieldPolicyProjector.Policy(List.of(
                new FieldPolicyProjector.Rule("org_id", "VISIBLE"),
                new FieldPolicyProjector.Rule("name", "VISIBLE")), "HIDDEN");
    }

    private List<String> run(QueryRunner.Plan plan) throws Exception {
        List<String> ids = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(plan.sql())) {
            for (int i = 0; i < plan.params().size(); i++) {
                ps.setObject(i + 1, plan.params().get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getString("org_id"));
                }
            }
        }
        return ids;
    }

    private QueryRunner.Plan planUnder(String path, int limit) {
        return runner.plan(new QueryRunner.Request("orgauth_ai_demo.org_flat", "ALLOW",
                List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", path)),
                visible(), limit, false));
    }

    @Test
    @DisplayName("Q1 UNDER 子树：OU_A 命中 3 行（自身 + 两个子节点）")
    void q1Subtree() throws Exception {
        assertEquals(List.of("OU_A", "OU_A1", "OU_A2"), run(planUnder("OU_ROOT.OU_A", 100)));
    }

    @Test
    @DisplayName("Q2 另一棵子树：OU_B 命中 2 行，且不串到 OU_A")
    void q2AnotherSubtree() throws Exception {
        assertEquals(List.of("OU_B", "OU_B1"), run(planUnder("OU_ROOT.OU_B", 100)));
    }

    @Test
    @DisplayName("Q3 ALL：不附加谓词 → 全表 7 行（且仍受 LIMIT 约束）")
    void q3AllRows() throws Exception {
        QueryRunner.Plan plan = runner.plan(new QueryRunner.Request("orgauth_ai_demo.org_flat",
                "ALLOW", List.of(new RowFilterSqlTranslator.Filter("*", "ALL", null)),
                visible(), 100, false));
        assertEquals(7, run(plan).size());
        assertFalse(plan.sql().contains("WHERE"), plan.sql());
    }

    @Test
    @DisplayName("Q4 【必过】含 % 的字面值：UNDER 'OU_ROOT.OU_A%' 只命中那一行，不误匹配子树")
    void q4WildcardIsLiteral() throws Exception {
        List<String> ids = run(planUnder("OU_ROOT.OU_A%", 100));
        assertEquals(List.of("OU_A_PCT"), ids,
                "若用了 LIKE，这里会返回 OU_A 子树（错误）；参数化后才只匹配字面 %");
    }

    @Test
    @DisplayName("Q5 【必过】先过滤后分页：limit=2 且 UNDER OU_A → 两行都属于 A 子树")
    void q5FilterBeforeLimit() throws Exception {
        List<String> ids = run(planUnder("OU_ROOT.OU_A", 2));
        assertEquals(2, ids.size());
        // 若"先 LIMIT 再过滤"，命中的可能是 OU_ROOT/OU_A 之外的行；这里必须是 A 子树成员
        assertTrue(List.of("OU_A", "OU_A1", "OU_A2").containsAll(ids), "越界行：" + ids);
    }

    @Test
    @DisplayName("Q6 空 filters：默认拒绝（不执行查询）")
    void q6EmptyFiltersRejected() {
        SqlTranslationException e = org.junit.jupiter.api.Assertions.assertThrows(
                SqlTranslationException.class, () -> runner.plan(new QueryRunner.Request(
                        "orgauth_ai_demo.org_flat", "ALLOW", List.of(), visible(), 10, false)));
        assertEquals("SQL_EMPTY_FILTERS_REJECTED", e.reason());
    }

    @Test
    @DisplayName("Q7 MASKED 在 SQL 内掩码：phone 返回 '13***'，数据库不给明文")
    void q7MaskedInSql() throws Exception {
        QueryRunner.Plan plan = runner.plan(new QueryRunner.Request("orgauth_ai_demo.org_flat",
                "ALLOW",
                List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", "OU_ROOT.OU_A")),
                new FieldPolicyProjector.Policy(List.of(
                        new FieldPolicyProjector.Rule("org_id", "VISIBLE"),
                        new FieldPolicyProjector.Rule("phone", "MASKED")), "HIDDEN"),
                1, false));
        assertTrue(plan.sql().contains("left(phone::text, 2) || '***'"), plan.sql());
        try (PreparedStatement ps = connection.prepareStatement(plan.sql())) {
            for (int i = 0; i < plan.params().size(); i++) {
                ps.setObject(i + 1, plan.params().get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("13***", rs.getString("phone"));
            }
        }
    }

    @Test
    @DisplayName("Q8 HIDDEN 不进 SELECT：结果集里没有 org_id 之外的未授权列")
    void q8HiddenNotSelected() throws Exception {
        QueryRunner.Plan plan = runner.plan(new QueryRunner.Request("orgauth_ai_demo.org_flat",
                "ALLOW",
                List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", "OU_ROOT.OU_A")),
                new FieldPolicyProjector.Policy(List.of(
                        new FieldPolicyProjector.Rule("name", "VISIBLE"),
                        new FieldPolicyProjector.Rule("phone", "HIDDEN")), "HIDDEN"),
                1, false));
        assertFalse(plan.sql().contains("phone"), plan.sql());
        try (PreparedStatement ps = connection.prepareStatement(plan.sql())) {
            for (int i = 0; i < plan.params().size(); i++) {
                ps.setObject(i + 1, plan.params().get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("华东事业部", rs.getString("name"));
                assertFalse(hasColumn(rs, "phone"), "HIDDEN 列不得出现在结果集");
            }
        }
    }

    private static boolean hasColumn(ResultSet rs, String name) throws Exception {
        int count = rs.getMetaData().getColumnCount();
        for (int i = 1; i <= count; i++) {
            if (name.equalsIgnoreCase(rs.getMetaData().getColumnLabel(i))) {
                return true;
            }
        }
        return false;
    }
}
