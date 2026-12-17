package com.orgauth.aiquery.retrieval;

import com.orgauth.aiquery.FieldPolicyProjector;
import com.orgauth.aiquery.RowFilterSqlTranslator;

import java.util.ArrayList;
import java.util.List;

/**
 * 演示用排序器：直接读表里的 {@code score} 列（四步编排 RAG 验收）。
 *
 * <p><b>本版没有真实 embedding</b>，这是刻意的：本期要验的是"过滤与排序的先后"，
 * 换成真模型只会引入不确定性。接真模型时**只换本类**，{@code RetrievalGateway} 一行不改。</p>
 *
 * <p>生成的一条语句：</p>
 * <pre>
 * SELECT &lt;projection&gt; FROM &lt;view&gt; [WHERE ...] ORDER BY score DESC, id LIMIT ?
 * </pre>
 *
 * <p>{@code ORDER BY score DESC, id} 里的 {@code id} 不是装饰：分数相同时没有次序，
 * 测试会随机红（§九-7）。</p>
 */
public final class DemoScoreRanker implements Ranker {

    /** 分数列与兜底排序列（物理列名由配置给，不来自用户输入）。 */
    private final String scoreColumn;
    private final String tieBreakerColumn;
    private final java.util.Map<String, String> viewToTable;

    public DemoScoreRanker(java.util.Map<String, String> viewToTable) {
        this(viewToTable, "score", "id");
    }

    public DemoScoreRanker(java.util.Map<String, String> viewToTable,
                           String scoreColumn, String tieBreakerColumn) {
        this.viewToTable = viewToTable == null ? java.util.Map.of() : java.util.Map.copyOf(viewToTable);
        this.scoreColumn = scoreColumn;
        this.tieBreakerColumn = tieBreakerColumn;
    }

    @Override
    public String name() {
        return "demo-score";
    }

    @Override
    public RankedQuery plan(RetrievalRequest request) {
        String table = tableOf(request.view());
        // 投影里必须同时带上排序所需的列（score/id）：否则 ORDER BY 引用不到它们
        List<String> items = new ArrayList<>(request.select().selectItems());
        items.add(scoreColumn + " AS " + scoreColumn);

        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(String.join(", ", items))
                .append(" FROM ").append(table)
                .append(request.where().clause())
                // 过滤在 WHERE、排序紧随其后、截断在最后——三者同一条语句（§9.3-一）
                .append(" ORDER BY ").append(scoreColumn).append(" DESC, ").append(tieBreakerColumn)
                .append(" LIMIT ?");

        List<Object> params = new ArrayList<>(request.where().params());
        params.add(request.limit());
        String text = sql.toString();
        com.orgauth.aiquery.QueryRunner.assertReadOnly(text);
        return new RankedQuery(text, List.copyOf(params),
                List.copyOf(appendIfAbsent(request.select().visible(), scoreColumn)));
    }

    private static List<String> appendIfAbsent(List<String> fields, String extra) {
        List<String> copy = new ArrayList<>(fields);
        if (!copy.contains(extra)) {
            copy.add(extra);
        }
        return copy;
    }

    private String tableOf(String view) {
        String table = viewToTable.get(view);
        if (table == null) {
            // 视图不在白名单：不做任何猜测（不拼 view 当表名）
            throw new com.orgauth.aiquery.SqlTranslationException(
                    "RETRIEVAL_FILTER_UNSUPPORTED", "未知检索视图：" + view);
        }
        return table;
    }

    /** 便于调用方声明"物理表 → 视图"映射。 */
    public static Ranker of(String view, String table) {
        return new DemoScoreRanker(java.util.Map.of(view, table));
    }

    /** 供断言：投影里是否包含某个字段。 */
    static boolean projects(FieldPolicyProjector.Projection projection, String field) {
        return projection.visible().contains(field);
    }
}
