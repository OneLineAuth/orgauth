package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.aiquery.FieldPolicyProjector;
import com.orgauth.aiquery.RowFilterSqlTranslator;
import com.orgauth.aiquery.retrieval.DemoScoreRanker;
import com.orgauth.aiquery.retrieval.Ranker;
import com.orgauth.authz.api.RetrievalController;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.authz.domain.FieldAccess;
import com.orgauth.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 检索网关（契约 §9.3）——单测 3–6。
 *
 * <p>两个重点：</p>
 * <ol>
 *   <li><b>不该检索时一次都不检索</b>：DENY / 空过滤 / 未知 op 都必须用
 *       {@code never()} 断言 ranker 与执行器没被调用；</li>
 *   <li><b>回包结构本身就是契约</b>：只有 {@code hits}，没有 total / filtered_count——
 *       断言打在 JSON 上（上次配额能力 的教训：中层绿、回包错）。</li>
 * </ol>
 */
class RetrievalGatewayTest {

    private static final String TENANT = "T-ASOF-DEMO";
    private static final Map<String, String> COLUMNS = Map.of(
            "doc_id", "doc_id", "title", "title", "content", "content", "org_path", "org_path");

    private AuthorizationAppService authz;
    private Ranker ranker;
    private RetrievalGateway gateway;
    private List<String> executedSql;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        authz = mock(AuthorizationAppService.class);
        // 真实 ranker / 翻译 / 投影：本测试要验的是编排，不是替身
        ranker = new DemoScoreRanker(Map.of("kb.chunk", "orgauth_ai_demo.doc_chunk"));
        executedSql = new ArrayList<>();
        RetrievalGateway.SqlExecutor executor = (sql, params) -> {
            executedSql.add(sql);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("doc_id", "DOC-A-1");
            row.put("content", "华东***");
            row.put("score", 0.5);
            return List.of(row);
        };
        gateway = new RetrievalGateway(authz, ranker,
                new RowFilterSqlTranslator(COLUMNS), new FieldPolicyProjector(COLUMNS), executor);
        ResourceOwnershipMapper ownership = mock(ResourceOwnershipMapper.class);
        when(ownership.find(any(), any(), any())).thenReturn(Map.of("org_id", "OU-PLANTA"));
        ReflectionTestUtils.setField(gateway, "ownershipResolver", ownership);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private RetrievalGateway.Command cmd(boolean allowEmpty) {
        return new RetrievalGateway.Command(TENANT, "P-ASOF2", null, "kb.chunk", "结算", 2, allowEmpty);
    }

    private static CheckDtos.FieldPolicy visiblePolicy() {
        return new CheckDtos.FieldPolicy("EXPLICIT", List.of(
                new CheckDtos.FieldAccessEntry("doc_id", FieldAccess.FULL),
                new CheckDtos.FieldAccessEntry("content", FieldAccess.MASKED)),
                FieldAccess.HIDDEN);
    }

    private static CheckDtos.Response allow(List<CheckDtos.RowFilter> filters) {
        // 17 参构造器：decision..grantSources（含 field_policy）——比 21 参主构造器少 quota 等尾部
        return new CheckDtos.Response("ALLOW", filters, "Role:R", null, false, null, null,
                false, true, null, null, null, null, null, null, visiblePolicy(), null);
    }

    private static CheckDtos.Response deny(String reason) {
        return new CheckDtos.Response("DENY", List.of(), reason, null, false, null, null,
                false, true, null, null, null, null, null, null, visiblePolicy(), null);
    }

    @Test
    @DisplayName("#3 decision != ALLOW → 不检索：执行器零调用、回 403 + 上游 reason")
    void denyDoesNotRetrieve() {
        when(authz.check(any())).thenReturn(deny("NO_GRANT_IN_DIMENSION: kb"));

        RetrievalGateway.RetrievalException e = assertThrows(RetrievalGateway.RetrievalException.class,
                () -> gateway.retrieve(cmd(false)));

        assertEquals(403, e.status());
        assertEquals("NO_GRANT_IN_DIMENSION: kb", e.reason(), "reason 原样透传");
        assertTrue(executedSql.isEmpty(), "不得执行任何 SQL");
    }

    @Test
    @DisplayName("#4 ALLOW + 空 filters + 开关关闭 → RETRIEVAL_EMPTY_FILTERS_REJECTED，库未被执行")
    void emptyFiltersRejectedWithoutExecution() {
        when(authz.check(any())).thenReturn(allow(List.of()));

        RetrievalGateway.RetrievalException e = assertThrows(RetrievalGateway.RetrievalException.class,
                () -> gateway.retrieve(cmd(false)));

        assertEquals(500, e.status());
        assertEquals("RETRIEVAL_EMPTY_FILTERS_REJECTED", e.reason());
        assertTrue(executedSql.isEmpty(), "拒绝必须在执行之前");
    }

    @Test
    @DisplayName("#5 未知 op → RETRIEVAL_FILTER_UNSUPPORTED（不是 SQL_ 前缀，一类失败一个前缀）")
    void unknownOpUsesRetrievalPrefix() {
        when(authz.check(any())).thenReturn(
                allow(List.of(new CheckDtos.RowFilter("org_path", "LIKE", "OU_A%"))));

        RetrievalGateway.RetrievalException e = assertThrows(RetrievalGateway.RetrievalException.class,
                () -> gateway.retrieve(cmd(false)));

        assertEquals(500, e.status());
        assertEquals("RETRIEVAL_FILTER_UNSUPPORTED", e.reason());
        assertTrue(executedSql.isEmpty());
    }

    @Test
    @DisplayName("#6 回包只有 hits：JSON 里不存在 total / filtered_count / hidden 之类键")
    void responseHasOnlyHits() throws Exception {
        // 直接测控制器：契约字段是在最外层拼的，断言必须打在 JSON 上
        when(authz.check(any())).thenReturn(
                allow(List.of(new CheckDtos.RowFilter("org_path", "UNDER", "OU_ROOT.OU_A"))));
        ObjectMapper om = new ObjectMapper().registerModule(new JavaTimeModule());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new RetrievalController(gateway))
                .setMessageConverters(
                        new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(om))
                .build();

        mvc.perform(post("/api/v1/ai/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Tenant-Id", TENANT)
                        .content("""
                                {"view":"kb.chunk","query":"结算","limit":2,
                                 "subject":{"party_id":"P-ASOF2"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hits").isArray())
                .andExpect(jsonPath("$.data.hits[0].doc_id").value("DOC-A-1"))
                .andExpect(jsonPath("$.data.hits[0].content").value("华东***"))
                .andExpect(jsonPath("$.data.total").doesNotExist())
                .andExpect(jsonPath("$.data.filtered_count").doesNotExist())
                .andExpect(jsonPath("$.data.hidden").doesNotExist());
    }
}
