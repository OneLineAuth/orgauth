package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 契约 v2.0 §1/§5 的 wire 形态回归：<b>一律 snake_case</b>。
 *
 * <p>服务全局 Jackson 是 {@code SNAKE_CASE}；若有人给 record 组件加 {@code @JsonProperty("partyId")}
 * 或把 DTO 改成 camelCase 手工映射，接口就会与契约文档悄悄分裂。这里用与服务相同的命名策略
 * 做一次"请求能读出、响应能写出"的双向断言，把 wire 名锁死。</p>
 */
class CheckContractV2WireTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            // 与 Spring Boot 默认一致（JacksonAutoConfiguration 关闭时间戳序列化）
            .configure(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    @Test
    @DisplayName("v2 请求：subject.party_id / acting_assignment_id / context.dimension 均可读")
    void deserializesV2Request() throws Exception {
        String body = """
                {"subject":{"party_id":"P-1","acting_assignment_id":"AS-1"},
                 "context":{"as_of":"2026-06-01T00:00:00Z","as_known_at":"2026-06-15T00:00:00Z",
                            "dimension":"LEGAL_ENTITY"},
                 "action":"order:delete",
                 "resource":{"type":"order","id":"O-1","context_attributes":{"org_id":"OU-A"}}}
                """;

        CheckDtos.Request request = JSON.readValue(body, CheckDtos.Request.class);

        assertEquals("P-1", request.subject().partyId());
        assertEquals("AS-1", request.subject().actingAssignmentId());
        assertEquals("LEGAL_ENTITY", request.context().dimension());
        assertNull(request.principal(), "v2 请求不应产生 v1 过渡字段");
    }

    @Test
    @DisplayName("v1 请求（仅 principal）仍可反序列化，交由任职解析过渡")
    void stillDeserializesLegacyPrincipal() throws Exception {
        String body = """
                {"principal":{"party_id":"P-9"},"action":"order:read",
                 "resource":{"type":"order","id":"O-2","context_attributes":{"org_id":"OU-A"}}}
                """;

        CheckDtos.Request request = JSON.readValue(body, CheckDtos.Request.class);

        assertNull(request.subject());
        assertEquals("P-9", request.principal().partyId());
    }

    @Test
    @DisplayName("200 响应：subject_context 以 snake_case 输出，且 dimension 是实际生效值")
    void serializesSubjectContextInSnakeCase() throws Exception {
        CheckDtos.Response response = new CheckDtos.Response(
                "ALLOW", List.of(CheckDtos.RowFilter.all()), "Role:R", "7", false, "7", "FAST",
                false, true,
                new CheckDtos.SubjectContext("AS-1", "LE-1", "OU-1"), "LEGAL_ENTITY");

        JsonNode node = JSON.readTree(JSON.writeValueAsString(response));

        assertTrue(node.has("subject_context"), "契约 v2.0 §5 要求 subject_context");
        assertTrue(!node.has("subjectContext"), "wire 名必须是 snake_case");
        assertEquals("AS-1", node.path("subject_context").path("assignment_id").asText());
        assertEquals("LE-1", node.path("subject_context").path("legal_entity_id").asText());
        assertEquals("OU-1", node.path("subject_context").path("org_unit_id").asText());
        assertEquals("LEGAL_ENTITY", node.path("dimension").asText());
    }

    @Test
    @DisplayName("200 响应：field_policy 以 snake_case 输出，未声明 uncovered=HIDDEN")
    void serializesFieldPolicyInSnakeCase() throws Exception {
        CheckDtos.Response response = new CheckDtos.Response(
                "ALLOW", List.of(CheckDtos.RowFilter.all()), "Role:R", "7", false, "7", "FAST",
                false, true,
                new CheckDtos.SubjectContext("AS-1", "LE-1", "OU-1"), "LEGAL_ENTITY",
                "sha256:abc123", Instant.parse("2026-06-01T00:00:00Z"),
                Instant.parse("2026-06-15T00:00:00Z"), null,
                new CheckDtos.FieldPolicy(CheckDtos.FieldPolicy.MODE_EXPLICIT,
                        List.of(new CheckDtos.FieldAccessEntry("f1",
                                com.orgauth.authz.domain.FieldAccess.MASKED)),
                        com.orgauth.authz.domain.FieldAccess.HIDDEN));

        JsonNode node = JSON.readTree(JSON.writeValueAsString(response));

        assertTrue(node.has("field_policy"), "契约 v1.3 S3 要求 field_policy");
        assertTrue(!node.has("fieldPolicy"), "wire 名必须是 snake_case");
        assertEquals("EXPLICIT", node.path("field_policy").path("mode").asText());
        assertEquals("HIDDEN", node.path("field_policy").path("uncovered").asText());
        assertEquals("f1", node.path("field_policy").path("fields").get(0).path("field").asText());
        assertEquals("MASKED", node.path("field_policy").path("fields").get(0).path("access").asText());
    }

    @Test
    @DisplayName("200 响应：scope_policy_hash / as_of / as_known_at 三个 §5 字段以 snake_case 输出")
    void serializesScopePolicyHashAndTemporalAxes() throws Exception {
        Instant asOf = Instant.parse("2026-06-01T00:00:00Z");
        Instant asKnownAt = Instant.parse("2026-06-15T00:00:00Z");
        CheckDtos.Response response = new CheckDtos.Response(
                "ALLOW", List.of(CheckDtos.RowFilter.all()), "Role:R", "7", false, "7", "FAST",
                false, true,
                new CheckDtos.SubjectContext("AS-1", "LE-1", "OU-1"), "LEGAL_ENTITY",
                "sha256:abc123", asOf, asKnownAt);

        JsonNode node = JSON.readTree(JSON.writeValueAsString(response));

        assertTrue(node.has("scope_policy_hash"), "契约 §5：ALLOW 必填 scope_policy_hash");
        assertTrue(!node.has("scopePolicyHash"), "wire 名必须是 snake_case");
        assertEquals("sha256:abc123", node.path("scope_policy_hash").asText());
        assertTrue(node.has("as_of"), "契约 §5：as_of 恒有");
        assertTrue(node.has("as_known_at"), "契约 §5：as_known_at 恒有");
        assertEquals("2026-06-01T00:00:00Z", node.path("as_of").asText());
        assertEquals("2026-06-15T00:00:00Z", node.path("as_known_at").asText());
    }
}
