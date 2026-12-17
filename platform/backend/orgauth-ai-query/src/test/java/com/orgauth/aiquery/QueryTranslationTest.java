package com.orgauth.aiquery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 问数 SDK 翻译层（契约 §9.2）—— 单测 10 条。
 *
 * <p>这里断言的是**SQL 文本与绑定参数**：文本里不得出现任何用户值、不得出现 {@code LIKE}，
 * 参数顺序与占位符一一对应。真正的语义验证（通配符不误匹配、先过滤后分页）在真库 Q1–Q8。</p>
 */
class QueryTranslationTest {

    private static final Map<String, String> COLUMNS = Map.of(
            "org_path", "org_path",
            "org_id", "org_id",
            "name", "name",
            "phone", "phone");

    private static final FieldPolicyProjector.Policy ALL_VISIBLE =
            new FieldPolicyProjector.Policy(List.of(
                    new FieldPolicyProjector.Rule("org_id", "VISIBLE"),
                    new FieldPolicyProjector.Rule("name", "VISIBLE")), "HIDDEN");

    private QueryRunner runner() {
        return new QueryRunner(new RowFilterSqlTranslator(COLUMNS),
                new FieldPolicyProjector(COLUMNS));
    }

    private QueryRunner.Request under(String value) {
        return new QueryRunner.Request("t_org_flat", "ALLOW",
                List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", value)),
                ALL_VISIBLE, 10, false);
    }

    @Test
    @DisplayName("#1 UNDER → (path = ? OR starts_with(path, ? || '.'))，且**不含 LIKE**")
    void underUsesStartsWithNotLike() {
        QueryRunner.Plan plan = runner().plan(under("OU_A"));

        assertTrue(plan.sql().contains("(org_path = ? OR starts_with(org_path, ? || '.'))"), plan.sql());
        assertFalse(plan.sql().toUpperCase().contains("LIKE"), "禁止 LIKE：" + plan.sql());
        // 两个路径参数 + 一个 LIMIT
        assertEquals(3, plan.params().size());
        assertEquals("OU_A", plan.params().get(0));
        assertEquals("OU_A", plan.params().get(1));
        assertEquals(10, plan.params().get(2));
    }

    @Test
    @DisplayName("#2 含通配符的值只作为**参数**出现，不进 SQL 文本（Q4 的单测侧）")
    void wildcardValueStaysParameter() {
        QueryRunner.Plan plan = runner().plan(under("OU_A%"));

        assertFalse(plan.sql().contains("OU_A%"), "用户值不得进 SQL 文本：" + plan.sql());
        assertEquals("OU_A%", plan.params().get(0));
        assertEquals("OU_A%", plan.params().get(1));
    }

    @Test
    @DisplayName("#3 ALL → 不附加谓词；与其它 filter 共存时只保留 ALL")
    void allDropsOtherFilters() {
        QueryRunner.Plan plan = runner().plan(new QueryRunner.Request("t_org_flat", "ALLOW",
                List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", "OU_A"),
                        new RowFilterSqlTranslator.Filter("*", "ALL", null)),
                ALL_VISIBLE, 5, false));

        assertFalse(plan.sql().contains("WHERE"), "ALL 不应产生 WHERE：" + plan.sql());
        assertEquals(List.of(5), plan.params(), "只有 LIMIT 一个参数");
    }

    @Test
    @DisplayName("#4 未知 op → SQL_TRANSLATION_UNSUPPORTED（不得静默忽略）")
    void unknownOpRejected() {
        SqlTranslationException e = assertThrows(SqlTranslationException.class, () ->
                runner().plan(new QueryRunner.Request("t_org_flat", "ALLOW",
                        List.of(new RowFilterSqlTranslator.Filter("org_path", "LIKE", "OU_A%")),
                        ALL_VISIBLE, 10, false)));
        assertEquals("SQL_TRANSLATION_UNSUPPORTED", e.reason());
    }

    @Test
    @DisplayName("#5 非法字段名（大写/含特殊字符）→ SQL_FIELD_NOT_ALLOWED")
    void illegalFieldRejected() {
        SqlTranslationException e = assertThrows(SqlTranslationException.class, () ->
                runner().plan(new QueryRunner.Request("t_org_flat", "ALLOW",
                        List.of(new RowFilterSqlTranslator.Filter("org_path; DROP", "UNDER", "OU_A")),
                        ALL_VISIBLE, 10, false)));
        assertEquals("SQL_FIELD_NOT_ALLOWED", e.reason());
    }

    @Test
    @DisplayName("#6 字段不在视图白名单 → SQL_FIELD_NOT_ALLOWED")
    void unmappedFieldRejected() {
        SqlTranslationException e = assertThrows(SqlTranslationException.class, () ->
                runner().plan(new QueryRunner.Request("t_org_flat", "ALLOW",
                        List.of(new RowFilterSqlTranslator.Filter("salary", "UNDER", "x")),
                        ALL_VISIBLE, 10, false)));
        assertEquals("SQL_FIELD_NOT_ALLOWED", e.reason());
    }

    @Test
    @DisplayName("#7 HIDDEN 不进 SELECT；MASKED 在 SQL 表达式内掩码；uncovered=null 按 HIDDEN")
    void hiddenAndMasked() {
        QueryRunner.Plan plan = runner().plan(new QueryRunner.Request("t_org_flat", "ALLOW",
                List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", "OU_A")),
                new FieldPolicyProjector.Policy(List.of(
                        new FieldPolicyProjector.Rule("name", "VISIBLE"),
                        new FieldPolicyProjector.Rule("phone", "MASKED"),
                        new FieldPolicyProjector.Rule("org_id", "HIDDEN")), null),
                10, false));

        assertTrue(plan.sql().contains("name AS name"), plan.sql());
        assertTrue(plan.sql().contains("left(phone::text, 2) || '***' AS phone"), plan.sql());
        assertFalse(plan.sql().contains("org_id"), "HIDDEN 不得出现在 SELECT：" + plan.sql());
        assertEquals(List.of("name", "phone"), plan.fields());
    }

    @Test
    @DisplayName("#8 ALLOW + 空 filters → SQL_EMPTY_FILTERS_REJECTED；显式开关才放行且仍有 LIMIT")
    void emptyFiltersRejectedUnlessExplicitlyAllowed() {
        SqlTranslationException e = assertThrows(SqlTranslationException.class, () ->
                runner().plan(new QueryRunner.Request("t_org_flat", "ALLOW", List.of(),
                        ALL_VISIBLE, 10, false)));
        assertEquals("SQL_EMPTY_FILTERS_REJECTED", e.reason());

        QueryRunner.Plan allowed = runner().plan(new QueryRunner.Request("t_org_flat", "ALLOW",
                List.of(), ALL_VISIBLE, 10, true));
        assertTrue(allowed.sql().endsWith("LIMIT ?"), allowed.sql());
        assertFalse(allowed.sql().contains("WHERE"), allowed.sql());
    }

    @Test
    @DisplayName("#9 decision != ALLOW → 不生成 SQL（DENY 的空数组不是全表）")
    void denyDoesNotPlan() {
        SqlTranslationException e = assertThrows(SqlTranslationException.class, () ->
                runner().plan(new QueryRunner.Request("t_org_flat", "DENY", List.of(),
                        ALL_VISIBLE, 10, false)));
        assertEquals("SQL_TRANSLATION_UNSUPPORTED", e.reason());
        assertEquals("SQL_TRANSLATION_UNSUPPORTED", assertThrows(SqlTranslationException.class, () ->
                runner().plan(new QueryRunner.Request("t_org_flat", "PENDING", List.of(),
                        ALL_VISIBLE, 10, false))).reason());
    }

    @Test
    @DisplayName("#10 LIMIT 恒存在且在最后；WHERE 在 LIMIT 之前；非法 limit 被拒")
    void limitAlwaysPresentAndLast() {
        QueryRunner.Plan plan = runner().plan(under("OU_A"));
        assertTrue(plan.sql().indexOf("WHERE") < plan.sql().indexOf("LIMIT"), plan.sql());
        assertEquals(10, plan.params().get(plan.params().size() - 1));

        assertThrows(SqlTranslationException.class, () -> runner().plan(
                new QueryRunner.Request("t_org_flat", "ALLOW",
                        List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", "OU_A")),
                        ALL_VISIBLE, 0, false)));
        assertThrows(SqlTranslationException.class, () -> runner().plan(
                new QueryRunner.Request("t_org_flat", "ALLOW",
                        List.of(new RowFilterSqlTranslator.Filter("org_path", "UNDER", "OU_A")),
                        ALL_VISIBLE, QueryRunner.MAX_LIMIT + 1, false)));
    }
}
