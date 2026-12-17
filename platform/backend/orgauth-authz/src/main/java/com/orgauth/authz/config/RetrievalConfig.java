package com.orgauth.authz.config;

import com.orgauth.aiquery.FieldPolicyProjector;
import com.orgauth.aiquery.RowFilterSqlTranslator;
import com.orgauth.aiquery.retrieval.DemoScoreRanker;
import com.orgauth.aiquery.retrieval.Ranker;
import com.orgauth.authz.app.RetrievalGateway;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

/**
 * 检索侧装配（四步编排 RAG，契约 §9.3）。
 *
 * <p><b>视图 → 物理列映射是配置，不是入参</b>：用户只能指定 {@code view} 逻辑名，
 * 物理表与列名不来自请求（否则就是 SQL 注入面）。检索的元数据字段来自索引 schema 的
 * 固定列表，非法配置在启动期就该失败——所以这里没有"运行期字段不认识"的路径。</p>
 *
 * <p>演示视图 {@code kb.chunk} 指向夹具表 {@code orgauth_ai_demo.doc_chunk}；
 * 真实数据源接入时只换这张映射与 {@link Ranker} 实现，网关不改。</p>
 */
@Configuration
public class RetrievalConfig {

    /** 检索视图的逻辑字段 → 物理列。 */
    static final Map<String, String> CHUNK_COLUMNS = Map.of(
            "doc_id", "doc_id",
            "title", "title",
            "content", "content",
            "org_path", "org_path");

    @Bean
    public RowFilterSqlTranslator retrievalFilterTranslator() {
        return new RowFilterSqlTranslator(CHUNK_COLUMNS);
    }

    @Bean
    public FieldPolicyProjector retrievalFieldProjector() {
        return new FieldPolicyProjector(CHUNK_COLUMNS);
    }

    @Bean
    public Ranker retrievalRanker() {
        return new DemoScoreRanker(Map.of("kb.chunk", "orgauth_ai_demo.doc_chunk"));
    }

    @Bean
    public RetrievalGateway.SqlExecutor retrievalSqlExecutor(JdbcTemplate jdbcTemplate) {
        // 执行是"调用方的事"：翻译层与 Ranker 都只产出 SQL + 参数
        return (sql, params) -> jdbcTemplate.queryForList(sql, params.toArray());
    }
}
