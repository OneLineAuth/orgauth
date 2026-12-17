package com.orgauth.aiquery;

import java.util.List;

/**
 * 行过滤 → SQL 谓词（四步编排 问数 SDK，契约 §9.2）。
 *
 * <p><b>两条不可协商的规则</b>：</p>
 * <ol>
 *   <li><b>禁止 {@code LIKE}</b>：{@code UNDER} 用
 *       {@code (path = ? OR starts_with(path, ? || '.'))}。路径值里出现 {@code %} / {@code _}
 *       时，{@code LIKE} 会把它当通配符——{@code OU_A%} 就能匹配到整个 OU_A 子树之外的行。</li>
 *   <li><b>值只走绑定参数</b>：SQL 文本里不出现任何用户值；字段名过白名单（正则 + 视图列映射），
 *       因为字段名无法参数化，只能白名单。</li>
 * </ol>
 *
 * <p>本类是纯函数：不连库、不做判定，只把"过滤条件"翻成"SQL 片段 + 参数"。</p>
 */
public final class RowFilterSqlTranslator {

    /** 字段名白名单：小写字母/下划线开头，后接小写字母/数字/下划线。 */
    private static final String FIELD_PATTERN = "[a-z_][a-z0-9_]*";

    /** 本版支持的 op（§9.2：只有两个）。 */
    public static final String OP_UNDER = "UNDER";
    public static final String OP_ALL = "ALL";

    /**
     * 一条过滤条件。
     *
     * @param field 逻辑字段名（须在列映射内）
     * @param op    {@code UNDER} / {@code ALL}
     * @param value 路径值（{@code ALL} 时为 null）
     */
    public record Filter(String field, String op, String value) {
    }

    /**
     * 翻译结果：谓词片段（不含 {@code WHERE}）与按顺序绑定的参数。
     *
     * @param predicates 形如 {@code (org_path = ? OR starts_with(org_path, ? || '.'))}
     * @param params     与占位符一一对应，顺序敏感
     * @param allOnly    true 表示命中了 {@code ALL}（调用方不应附加任何谓词）
     */
    public record Translated(List<String> predicates, List<Object> params, boolean allOnly) {
    }

    /**
     * 完整的 {@code WHERE} 片段（含前导空格；无谓词时为空串）。
     *
     * <p><b>为什么单独抽出来</b>：问数（§9.2）与检索（§9.3）的**过滤条件必须完全一致**，
     * 只是后半段不同（{@code LIMIT} vs {@code ORDER BY ... LIMIT}）。把 {@code WHERE}
     * 收敛到一处，检索侧就不需要（也不允许）另写一套过滤——这正是 §9.3-一
     * "不允许先取 TopK 再在应用层过滤"在代码结构上的保障。</p>
     *
     * @param clause 形如 {@code " WHERE (a = ? OR ...)"}；空串表示不附加任何谓词
     * @param params 与 {@code clause} 里的占位符顺序一致
     * @param allOnly 命中 {@code ALL}（语义上等价于"不附加谓词"，但来源不同，便于日志区分）
     */
    public record Where(String clause, List<Object> params, boolean allOnly) {
    }

    /** 生成 {@code WHERE} 片段；调用方负责把它接在 {@code FROM ...} 之后。 */
    public Where whereClause(List<Filter> filters) {
        Translated translated = translate(filters);
        if (translated.allOnly() || translated.predicates().isEmpty()) {
            return new Where("", List.of(), translated.allOnly());
        }
        return new Where(" WHERE " + String.join(" AND ", translated.predicates()),
                translated.params(), false);
    }

    private final java.util.Map<String, String> columnByField;

    /**
     * @param columnByField 视图的"逻辑字段 → 物理列"映射；不在这里的字段一律拒绝
     */
    public RowFilterSqlTranslator(java.util.Map<String, String> columnByField) {
        this.columnByField = columnByField == null ? java.util.Map.of() : java.util.Map.copyOf(columnByField);
    }

    /**
     * @throws SqlTranslationException 未知 op / 非法字段 / 非法形态（一律拒绝执行，不静默忽略）
     */
    public Translated translate(List<Filter> filters) {
        if (filters == null || filters.isEmpty()) {
            // 空数组的语义由调用方按 decision 解释（§9.2-一）；这里不替它决定
            return new Translated(List.of(), List.of(), false);
        }
        // §9.2：ALL 与其它 filter 共存时只保留 ALL（明确"不限行"）
        for (Filter filter : filters) {
            if (filter != null && OP_ALL.equalsIgnoreCase(filter.op())) {
                return new Translated(List.of(), List.of(), true);
            }
        }

        java.util.List<String> predicates = new java.util.ArrayList<>();
        java.util.List<Object> params = new java.util.ArrayList<>();
        for (Filter filter : filters) {
            if (filter == null) {
                throw unsupported("filter 为 null");
            }
            String op = filter.op() == null ? "" : filter.op().trim().toUpperCase(java.util.Locale.ROOT);
            if (!OP_UNDER.equals(op)) {
                // 未知 op 一律拒绝：静默忽略等于放开行范围（§9.2-一）
                throw unsupported("未知 op：" + filter.op());
            }
            String column = columnOf(filter.field());
            String value = filter.value();
            if (value == null || value.isBlank()) {
                throw unsupported("UNDER 缺少 value（字段 " + filter.field() + "）");
            }
            // 禁 LIKE：值里的 % / _ 必须当字面量
            predicates.add("(" + column + " = ? OR starts_with(" + column + ", ? || '.'))");
            params.add(value);
            params.add(value);
        }
        return new Translated(predicates, params, false);
    }

    private String columnOf(String field) {
        if (field == null || !field.matches(FIELD_PATTERN)) {
            throw new SqlTranslationException("SQL_FIELD_NOT_ALLOWED",
                    "字段名不合法：" + field);
        }
        String column = columnByField.get(field);
        if (column == null || !column.matches(FIELD_PATTERN)) {
            // 字段名无法参数化，只能白名单；不在映射内即拒绝
            throw new SqlTranslationException("SQL_FIELD_NOT_ALLOWED",
                    "字段不在该视图白名单内：" + field);
        }
        return column;
    }

    private static SqlTranslationException unsupported(String detail) {
        return new SqlTranslationException("SQL_TRANSLATION_UNSUPPORTED", detail);
    }
}
