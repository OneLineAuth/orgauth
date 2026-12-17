package com.orgauth.aiquery;

import java.util.ArrayList;
import java.util.List;

/**
 * 查询编排（四步编排 问数 SDK，契约 §9.2）。
 *
 * <p><b>四道闸，缺一不可</b>：</p>
 * <ol>
 *   <li>{@code decision != ALLOW} → 不生成 SQL（DENY 的 {@code row_filters} 是"没有行可读"）；</li>
 *   <li>{@code ALLOW + row_filters=[]} → 默认拒绝（{@code SQL_EMPTY_FILTERS_REJECTED}），
 *       只有显式 {@code allowEmptyFilters=true} 才按"不附加谓词"处理；</li>
 *   <li>{@code LIMIT} 必须有，且**不能**用它冒充权限过滤（它是分页，不是范围）；</li>
 *   <li>语句必须只读：{@code ;} / {@code --} / {@code /*} 一律拒绝。</li>
 * </ol>
 *
 * <p>本类只产出 {@code SQL 文本 + 绑定参数}，不执行、不连库；参数顺序与占位符一一对应。</p>
 */
public final class QueryRunner {

    /** 默认页大小；上限防止"分页当全表"的隐形放大。 */
    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 1000;

    /**
     * 一次查询的输入。
     *
     * @param table             物理表名（**由调用方配置，不来自用户输入**）
     * @param decision          {@code /check} 的 decision
     * @param filters           行过滤条件
     * @param policy            字段策略
     * @param limit             页大小（null → DEFAULT_LIMIT）
     * @param allowEmptyFilters 是否显式允许"ALLOW + 空过滤"
     */
    public record Request(String table, String decision, List<RowFilterSqlTranslator.Filter> filters,
                          FieldPolicyProjector.Policy policy, Integer limit,
                          boolean allowEmptyFilters) {
    }

    /**
     * @param sql    {@code SELECT ... FROM ... WHERE ... LIMIT ?}
     * @param params 绑定参数（谓词参数在前、LIMIT 在最后）
     */
    public record Plan(String sql, List<Object> params, List<String> fields) {
    }

    private final RowFilterSqlTranslator filterTranslator;
    private final FieldPolicyProjector projector;

    public QueryRunner(RowFilterSqlTranslator filterTranslator, FieldPolicyProjector projector) {
        this.filterTranslator = filterTranslator;
        this.projector = projector;
    }

    public Plan plan(Request request) {
        if ("DENY".equals(request.decision()) || "REQUIRE_APPROVAL".equals(request.decision())) {
            // §9.2-一：decision != ALLOW 不得执行查询；未知 decision 也按此处理（§9.1-一）
            throw new SqlTranslationException("SQL_TRANSLATION_UNSUPPORTED",
                    "decision 不是 ALLOW，拒绝生成查询：" + request.decision());
        }
        if (!"ALLOW".equals(request.decision())) {
            throw new SqlTranslationException("SQL_TRANSLATION_UNSUPPORTED",
                    "未知 decision，按 DENY 处理：" + request.decision());
        }

        List<RowFilterSqlTranslator.Filter> filters =
                request.filters() == null ? List.of() : request.filters();
        boolean empty = filters.isEmpty();
        if (empty && !request.allowEmptyFilters()) {
            // 空数组当全表是权限系统最典型的泄漏入口：默认拒绝，放宽必须显式
            throw new SqlTranslationException("SQL_EMPTY_FILTERS_REJECTED",
                    "ALLOW 但 row_filters 为空，且未显式开启 allow_empty_filters");
        }

        int limit = request.limit() == null ? DEFAULT_LIMIT : request.limit();
        if (limit <= 0 || limit > MAX_LIMIT) {
            throw new SqlTranslationException("SQL_TRANSLATION_UNSUPPORTED",
                    "limit 必须落在 1.." + MAX_LIMIT + "：" + limit);
        }

        String table = safeIdentifier(request.table(), "表名");
        FieldPolicyProjector.Projection projection = projector.project(request.policy());
        // 过滤条件统一由 translator 生成（检索侧共用同一段代码，见 §9.3-一）
        RowFilterSqlTranslator.Where where = filterTranslator.whereClause(filters);

        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(String.join(", ", projection.selectItems()))
                .append(" FROM ").append(table)
                .append(where.clause());
        List<Object> params = new ArrayList<>(where.params());
        sql.append(" LIMIT ?");
        params.add(limit);

        String text = sql.toString();
        assertReadOnly(text);
        return new Plan(text, List.copyOf(params), List.copyOf(projection.visible()));
    }

    /** 只读兜底：我们只拼 SELECT，但一旦有人把 table/字段名注入，这里能拦住。 */
    public static void assertReadOnly(String sql) {
        String normalized = sql.trim().toLowerCase(java.util.Locale.ROOT);
        if (!normalized.startsWith("select ")) {
            throw new SqlTranslationException("SQL_TRANSLATION_UNSUPPORTED", "只允许 SELECT：" + sql);
        }
        if (sql.contains(";") || sql.contains("--") || sql.contains("/*")) {
            throw new SqlTranslationException("SQL_TRANSLATION_UNSUPPORTED",
                    "语句包含非法片段（; / -- / /*）：拒绝");
        }
    }

    private static String safeIdentifier(String value, String what) {
        if (value == null || !value.matches("[a-z_][a-z0-9_]*(\\.[a-z_][a-z0-9_]*)?")) {
            throw new SqlTranslationException("SQL_TRANSLATION_UNSUPPORTED", what + "非法：" + value);
        }
        return value;
    }
}
