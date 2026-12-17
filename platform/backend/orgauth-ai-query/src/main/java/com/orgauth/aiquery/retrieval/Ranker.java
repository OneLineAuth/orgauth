package com.orgauth.aiquery.retrieval;

import com.orgauth.aiquery.FieldPolicyProjector;
import com.orgauth.aiquery.RowFilterSqlTranslator;

import java.util.List;

/**
 * 检索排序 SPI（四步编排 RAG，契约 §9.3）。
 *
 * <p><b>为什么返回"查询计划"而不是"结果列表"</b>：契约 §9.3-一 要求过滤、打分、截断在
 * **同一次查询**内完成。如果 SPI 返回 {@code List<Hit>}，实现者必然要先执行再返回——
 * 而"先取 TopK 再应用层过滤"正好就藏在这个形状里（TopK 被无权文档占满 → 召回 0）。
 * 让 SPI 只产出 SQL，执行位置被固定在调用方，过滤就无从"后置"。</p>
 *
 * <p>本模块不依赖 JDBC：执行由调用方（{@code RetrievalGateway}）注入。</p>
 */
public interface Ranker {

    /** 实现标识，用于日志/审计（例如 {@code demo-score}）。 */
    String name();

    /**
     * 生成单条检索语句。
     *
     * @throws com.orgauth.aiquery.SqlTranslationException 过滤条件无法翻译
     */
    RankedQuery plan(RetrievalRequest request);

    /**
     * @param view     逻辑视图名（物理表由 ranker 配置，不来自用户输入）
     * @param where    共用的过滤片段（来自 {@link RowFilterSqlTranslator#whereClause}）
     * @param select   投影（来自 {@link FieldPolicyProjector}，HIDDEN 已不在其中）
     * @param limit    TopK（必填、已校验上限）
     */
    record RetrievalRequest(String view, RowFilterSqlTranslator.Where where,
                            FieldPolicyProjector.Projection select, int limit) {
    }

    /**
     * @param sql    单条 SELECT（含 WHERE / ORDER BY / LIMIT）
     * @param params 绑定参数，顺序与占位符一致
     * @param fields 投影出的逻辑字段（回包里只允许出现这些键）
     */
    record RankedQuery(String sql, List<Object> params, List<String> fields) {
    }
}
