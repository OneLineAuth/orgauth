package com.orgauth.aiquery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 字段策略 → SELECT 列表（四步编排 问数 SDK，契约 §9.2-三-4）。
 *
 * <p><b>HIDDEN 不进 SELECT</b>、<b>MASKED 在 SQL 表达式里掩码</b>——两条都必须在 SQL 层完成：
 * 应用层掩码意味着"敏感列已经出库、只在内层对象里被遮住"，一旦有人把结果对象序列化/记日志，
 * 掩码就失效了。SQL 层掩码则让数据库返回的就是掩码后的值。</p>
 *
 * <p>{@code uncovered} 为 null 时按 {@code HIDDEN}（最严），与 §9.2 一致。</p>
 */
public final class FieldPolicyProjector {

    public static final String VISIBLE = "VISIBLE";
    public static final String MASKED = "MASKED";
    public static final String HIDDEN = "HIDDEN";

    /** 一条字段规则。 */
    public record Rule(String field, String access) {
    }

    /**
     * @param fields    字段规则（可为空）
     * @param uncovered 未列出的字段如何处理；null 视为 HIDDEN
     */
    public record Policy(List<Rule> fields, String uncovered) {
    }

    /**
     * 投影结果。
     *
     * @param selectItems 形如 {@code col} / {@code col AS field} / {@code left(col::text, 2) || '***' AS field}
     * @param visible     实际出现在 SELECT 里的逻辑字段（按顺序）
     */
    public record Projection(List<String> selectItems, List<String> visible) {
    }

    private final Map<String, String> columnByField;

    public FieldPolicyProjector(Map<String, String> columnByField) {
        this.columnByField = columnByField == null ? Map.of() : Map.copyOf(columnByField);
    }

    /**
     * @param policy 字段策略；{@code null} 表示"没有策略"——按最严处理（全部 HIDDEN）
     * @throws SqlTranslationException 字段名非法（{@code SQL_FIELD_NOT_ALLOWED}）
     */
    public Projection project(Policy policy) {
        List<String> items = new ArrayList<>();
        List<String> visible = new ArrayList<>();

        Map<String, String> accessByField = new LinkedHashMap<>();
        if (policy != null && policy.fields() != null) {
            for (Rule rule : policy.fields()) {
                if (rule == null || rule.field() == null) {
                    continue;
                }
                accessByField.put(rule.field(), normalize(rule.access()));
            }
        }
        // uncovered：null / 未知值一律 HIDDEN（宁可多脱敏）
        String uncovered = (policy == null) ? HIDDEN : normalize(policy.uncovered());

        for (Map.Entry<String, String> entry : accessByField.entrySet()) {
            String access = entry.getValue();
            if (HIDDEN.equals(access)) {
                continue;   // HIDDEN 不得出现在 SELECT
            }
            String field = entry.getKey();
            String column = columnOf(field);
            if (MASKED.equals(access)) {
                // 掩码在 SQL 内完成：数据库返回的就是掩码值（应用层掩码等于敏感值已出库）
                items.add(maskedExpression(column) + " AS " + field);
            } else {
                items.add(column + " AS " + field);
            }
            visible.add(field);
        }
        // uncovered=VISIBLE/MASKED 且未列出的字段：本版不自动补列（补列等于猜调用方要什么），
        // 由调用方在 columnByField 里显式声明；这里保持"只投影已声明字段"。
        if (items.isEmpty()) {
            throw new SqlTranslationException("SQL_FIELD_NOT_ALLOWED",
                    "没有任何可见字段（全部 HIDDEN）：拒绝生成空 SELECT，uncovered=" + uncovered);
        }
        return new Projection(items, visible);
    }

    /** 掩码表达式：保留前 2 个字符，其余用 *** 覆盖；仅在 SQL 内计算。 */
    static String maskedExpression(String column) {
        return "left(" + column + "::text, 2) || '***'";
    }

    private String columnOf(String field) {
        if (!field.matches("[a-z_][a-z0-9_]*")) {
            throw new SqlTranslationException("SQL_FIELD_NOT_ALLOWED", "字段名不合法：" + field);
        }
        String column = columnByField.get(field);
        if (column == null || !column.matches("[a-z_][a-z0-9_]*")) {
            throw new SqlTranslationException("SQL_FIELD_NOT_ALLOWED",
                    "字段不在该视图白名单内：" + field);
        }
        return column;
    }

    private static String normalize(String access) {
        String value = access == null ? "" : access.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (value) {
            case VISIBLE, MASKED -> value;
            // 未知 access 一律收紧为 HIDDEN（与内核 FieldAccessEntry 同口径）
            default -> HIDDEN;
        };
    }
}
