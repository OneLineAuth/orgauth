package com.orgauth.authz.app;

import com.orgauth.aiquery.FieldPolicyProjector;
import com.orgauth.aiquery.RowFilterSqlTranslator;
import com.orgauth.aiquery.SqlTranslationException;
import com.orgauth.aiquery.retrieval.Ranker;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索网关（四步编排 RAG，契约 §9.3）。
 *
 * <p><b>这一层只做三件事</b>：拿判定 → 校验过滤语义 → 把过滤/投影交给翻译层与 Ranker，
 * 再执行**一条** SQL。它刻意不持有"先查 TopK 再过滤"的可能：Ranker SPI 只产出语句，
 * {@code WHERE} 与 {@code LIMIT} 在同一条 SQL 里（§9.3-一）。</p>
 *
 * <p><b>回包只有 hits</b>：不返回被过滤条数、总命中数——存在性泄漏（§9.3-二）。</p>
 */
@Service
public class RetrievalGateway {

    /** 检索失败：{@code status} 是 HTTP 码，{@code reason} 用 §7.1 登记的前缀。 */
    public static class RetrievalException extends RuntimeException {
        private final int status;
        private final String reason;

        public RetrievalException(int status, String reason, String message) {
            super(message);
            this.status = status;
            this.reason = reason;
        }

        public int status() {
            return status;
        }

        public String reason() {
            return reason;
        }
    }

    /** 执行器：由宿主注入（本类不依赖 JDBC，便于替换 / 便于单测断言"没执行"）。 */
    public interface SqlExecutor {
        List<Map<String, Object>> query(String sql, List<Object> params);
    }

    public record Command(String tenantId, String partyId, String agentId,
                          String view, String query, Integer limit, boolean allowEmptyFilters) {
    }

    /** 回包：只有命中列表（每个 hit 只含有权字段）。 */
    public record Result(List<Map<String, Object>> hits) {
    }

    private final AuthorizationAppService authorizationService;
    private final Ranker ranker;
    private final RowFilterSqlTranslator translator;
    private final FieldPolicyProjector projector;
    private final SqlExecutor executor;

    @Autowired
    private ResourceOwnershipMapper ownershipResolver;

    @Autowired
    public RetrievalGateway(AuthorizationAppService authorizationService, Ranker ranker,
                            RowFilterSqlTranslator translator, FieldPolicyProjector projector,
                            SqlExecutor executor) {
        this.authorizationService = authorizationService;
        this.ranker = ranker;
        this.translator = translator;
        this.projector = projector;
        this.executor = executor;
    }

    public Result retrieve(Command cmd) {
        // ① 判定：decision != ALLOW 一律不检索（R5）
        CheckDtos.Response decision = authorizationService.check(checkRequest(cmd));
        String value = decision == null ? null : decision.decision();
        if (!"ALLOW".equals(value)) {
            // 原样透传上游 reason；未知 decision 也走这里（§9.1-一）
            throw new RetrievalException(403,
                    decision == null ? "RETRIEVAL_FILTER_UNSUPPORTED" : decision.reason(),
                    decision == null ? "判定缺失" : String.valueOf(decision.reason()));
        }

        // ② 过滤语义：ALLOW + [] 默认拒绝（R5 / §9.3-四）
        List<RowFilterSqlTranslator.Filter> filters = toFilters(decision.rowFilters());
        if (filters.isEmpty() && !cmd.allowEmptyFilters()) {
            throw new RetrievalException(500, "RETRIEVAL_EMPTY_FILTERS_REJECTED",
                    "ALLOW 但 row_filters 为空，且未显式开启 allow_empty_filters");
        }

        int limit = cmd.limit() == null ? 5 : cmd.limit();
        if (limit <= 0 || limit > 50) {
            throw new RetrievalException(400, "RETRIEVAL_FILTER_UNSUPPORTED",
                    "limit 必须落在 1..50：" + limit);
        }

        // ③ 翻译：过滤 + 投影（HIDDEN 不在 SQL、MASKED 在 SQL 内掩码）
        RowFilterSqlTranslator.Where where;
        FieldPolicyProjector.Projection projection;
        try {
            where = translator.whereClause(filters);
            projection = projector.project(toPolicy(decision.fieldPolicy()));
        } catch (SqlTranslationException e) {
            // 检索侧的失败原因用 RETRIEVAL_ 前缀（一类失败一个前缀，不复用 SQL_）
            throw new RetrievalException(500, "RETRIEVAL_FILTER_UNSUPPORTED", e.getMessage());
        }

        // ④ 单条 SQL：WHERE → ORDER BY → LIMIT（R1 的结构性保证）
        Ranker.RankedQuery planned = ranker.plan(
                new Ranker.RetrievalRequest(cmd.view(), where, projection, limit));

        List<Map<String, Object>> hits = new ArrayList<>();
        for (Map<String, Object> row : executor.query(planned.sql(), planned.params())) {
            Map<String, Object> hit = new LinkedHashMap<>();
            // 只输出投影允许的键：HIDDEN 字段根本不在 SQL 里，这里再挡一次"多带字段"
            for (String field : planned.fields()) {
                if (row.containsKey(field)) {
                    hit.put(field, row.get(field));
                }
            }
            hits.add(hit);
        }
        return new Result(List.copyOf(hits));
    }

    private CheckDtos.Request checkRequest(Command cmd) {
        Map<String, String> attrs = new LinkedHashMap<>();
        // 资源归属组织必须来自服务端登记表，不得用任何请求方/主体字段顶替
        Map<String, Object> ownership = ownershipResolver.find(cmd.tenantId(), "kb", cmd.view());
        Object ownedOrg = ownership == null ? null : ownership.get("org_id");
        if (ownedOrg == null || String.valueOf(ownedOrg).isBlank()) {
            throw new RetrievalException(409, "RETRIEVAL_VIEW_UNOWNED",
                    "该视图未登记归属组织：" + cmd.view());
        }
        attrs.put("org_id", String.valueOf(ownedOrg));
        attrs.put("view", cmd.view());
        if (cmd.query() != null) {
            attrs.put("query", cmd.query());
        }
        CheckDtos.Subject subject = new CheckDtos.Subject(cmd.partyId(), null, cmd.agentId(),
                cmd.agentId() == null || cmd.agentId().isBlank() ? null : cmd.partyId());
        return new CheckDtos.Request(cmd.tenantId(), subject, null, "kb:retrieve",
                new CheckDtos.Resource("kb", cmd.view(), attrs),
                new CheckDtos.Context(null, null, null));
    }

    private static List<RowFilterSqlTranslator.Filter> toFilters(List<CheckDtos.RowFilter> filters) {
        List<RowFilterSqlTranslator.Filter> result = new ArrayList<>();
        if (filters == null) {
            return result;
        }
        for (CheckDtos.RowFilter filter : filters) {
            if (filter == null) {
                continue;
            }
            result.add(new RowFilterSqlTranslator.Filter(filter.field(), filter.op(), filter.value()));
        }
        return result;
    }

    private static String toAccess(String kernelAccess) {
        return "FULL".equals(kernelAccess) ? "VISIBLE" : kernelAccess;
    }

    private static FieldPolicyProjector.Policy toPolicy(CheckDtos.FieldPolicy policy) {
        if (policy == null) {
            // 没有策略 = 最严（全部 HIDDEN），与 §9.2/§9.3 一致
            return new FieldPolicyProjector.Policy(List.of(), null);
        }
        List<FieldPolicyProjector.Rule> rules = new ArrayList<>();
        if (policy.fields() != null) {
            for (CheckDtos.FieldAccessEntry entry : policy.fields()) {
                rules.add(new FieldPolicyProjector.Rule(entry.field(),
                        // 内核枚举是 FULL/MASKED/HIDDEN；投影层用 VISIBLE 表示原值可见
                        entry.access() == null ? null : toAccess(entry.access().name())));
            }
        }
        return new FieldPolicyProjector.Policy(rules,
                policy.uncovered() == null ? null : policy.uncovered().name());
    }
}
