package com.orgauth.test.constraint;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>视图合法性</b>（UAT-6 / Gate 1 Q2 + Q4 裁决）。
 *
 * <p>Q2 把这条规则拆成三条、落在正确的表上；Q4 决定<b>不下沉数据库触发器</b>
 * （理由：规则依赖 {@code allowed_org_natures} 这个可配置 JSON，放进数据库会让"改配置"变成"改 schema"）。
 * 因此本类是<b>接口级用例（Phase 2）</b>，断言对象是下面 ①② 两个写入校验点：</p>
 * <ol>
 *   <li>① {@code org_hierarchy} 挂载：子节点 {@code org_nature} 必须 ∈ {@code view.allowed_org_natures}；</li>
 *   <li>② {@code reporting_relationship} 写入：载体类型必须与 {@code view.membership_carrier} 匹配
 *       （{@code membership_carrier} 取 ASSIGNMENT / ORG_MEMBERSHIP / BOTH）；</li>
 *   <li>③ 任职（{@code assignment}）<b>不隶属任何视图，不校验</b>——原架构 §9.2-7 的表述作废，
 *       {@code assignment} 也没有、不应该有 {@code view_id}。</li>
 * </ol>
 *
 * <p>启用条件：Phase 2 组织写入 API 就绪；运行前设置 {@code -Dorgauth.api.base}。
 * 当前 {@code @Disabled}，不计入 Gate 1 的数据库级覆盖。</p>
 */
@Disabled("Phase 2：组织/汇报写入 API 未就绪（Gate 1 Q4 裁决：UAT-6 为接口级验收）")
class ViewLegalityTest {

    private static final String BASE = System.getProperty("orgauth.api.base", "http://localhost:8080");

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @Test
    @DisplayName("UAT-6 ①：行政视图(allowed_org_natures=[EMPLOYMENT]) 下挂 VIRTUAL 子节点 → 422")
    void hierarchyWriteRejectsNatureOutsideAllowedList() throws Exception {
        String body = """
                {
                  "tenant_id": "T001",
                  "view_id": "V_ADMIN",
                  "parent_id": "OU-GROUP",
                  "child_id": "OU-COM-IT",
                  "path": "GROUP.OU_COM_IT",
                  "valid_from": "2024-06-01"
                }
                """;

        HttpResponse<String> response = post("/api/v1/org-hierarchies", body);

        assertThat(response.statusCode())
                .as("视图合法性由服务层校验后返回 422（不是让 INSERT 撞 DB 异常）")
                .isEqualTo(422);
        assertThat(response.body())
                .as("错误码必须走 TS-ORG-xxxx 分段，便于前端做引导")
                .contains("TS-ORG");
    }

    @Test
    @DisplayName("UAT-6 ① 反向：矩阵视图(allowed_org_natures 含 VIRTUAL) → 允许")
    void hierarchyWriteAcceptsNatureInsideAllowedList() throws Exception {
        String body = """
                {
                  "tenant_id": "T001",
                  "view_id": "V_MATRIX",
                  "parent_id": "OU-GROUP",
                  "child_id": "OU-COM-IT",
                  "path": "GROUP.OU_COM_IT",
                  "valid_from": "2024-06-01"
                }
                """;

        HttpResponse<String> response = post("/api/v1/org-hierarchies", body);

        assertThat(response.statusCode()).isIn(200, 201);
    }

    @Test
    @DisplayName("UAT-6 ②：membership_carrier=ASSIGNMENT 的视图，写入 ORG_MEMBERSHIP 载体的 SOLID → 422")
    void reportingWriteRejectsCarrierMismatch() throws Exception {
        String body = """
                {
                  "tenant_id": "T001",
                  "view_id": "V_ADMIN",
                  "sub_carrier_type": "ORG_MEMBERSHIP",
                  "sub_carrier_id": "M-004",
                  "sup_carrier_type": "ASSIGNMENT",
                  "sup_carrier_id": "A-001",
                  "relationship_type": "SOLID",
                  "valid_from": "2024-06-01"
                }
                """;

        HttpResponse<String> response = post("/api/v1/reporting-relationships", body);

        assertThat(response.statusCode())
                .as("载体类型与视图的 membership_carrier 不匹配必须拒绝")
                .isEqualTo(422);
        assertThat(response.body()).contains("TS-ORG");
    }

    @Test
    @DisplayName("UAT-6 ③：任职写入不校验视图（assignment 没有 view_id，原 §9.2-7 已作废）")
    void assignmentWriteIsNotValidatedAgainstAnyView() throws Exception {
        String body = """
                {
                  "tenant_id": "T001",
                  "party_id": "P-001",
                  "org_unit_id": "OU-SALES-EAST",
                  "org_nature": "EMPLOYMENT",
                  "is_primary": true,
                  "valid_from": "2024-06-01"
                }
                """;

        HttpResponse<String> response = post("/api/v1/assignments", body);

        assertThat(response.statusCode())
                .as("裁决 Q2：任职不隶属视图，任何'按视图校验任职'的实现都是错的")
                .isIn(200, 201);
    }

    private HttpResponse<String> post(String path, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(BASE + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
