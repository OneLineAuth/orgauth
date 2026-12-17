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
 * 验证规则：<b>撤销拦截</b>（UAT-5 / 架构文档 §9.2 第 5 条 / B3 §5 R03 / B3 §10 T1）。
 *
 * <p><b>验收层级：接口级（Phase 2）。</b>Gate 1 Q4 裁决撤销了 G-2 触发器提案，理由：</p>
 * <blockquote>
 * 撤销只有一条合法路径（变更工单），把规则放进引擎才能给出"引导至 FROZEN"的交互；
 * 加触发器会让错误信息退化成 SQL 异常。
 * </blockquote>
 *
 * <p>因此本类断言的对象从"数据库拒绝 UPDATE lifecycle_status"改为"变更预览接口给出 BLOCK 级阻断
 * 并建议转冻结"。数据库层<b>不再</b>对 DISSOLVED 施加约束——这是裁决的明确取舍，
 * 不要为了让它变绿而重新加触发器。</p>
 *
 * <p>启用条件：Phase 2 变更引擎（影响预览 API）就绪；运行前设置 {@code -Dorgauth.api.base}。
 * 当前 {@code @Disabled}，不计入 Gate 1 的数据库级覆盖。</p>
 */
@Disabled("Phase 2：变更引擎/影响预览 API 未就绪（Gate 1 Q4 裁决：UAT-5 为接口级验收）")
class DissolveInterceptTest {

    private static final String BASE = System.getProperty("orgauth.api.base", "http://localhost:8080");

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @Test
    @DisplayName("UAT-5 / B3 T1：对 30 人在职的部门发起 DISSOLVE → 预览返回 BLOCK 并引导至 FROZEN")
    void dissolvePreviewIsBlockedWhileActiveAssignmentsExist() throws Exception {
        String body = """
                {
                  "tenant_id": "T001",
                  "change_type": "DISSOLVE",
                  "target_org_unit_id": "OU-WITH-30-ACTIVE",
                  "effect_date": "2024-07-01",
                  "operator_id": "OP-HR-01"
                }
                """;

        HttpResponse<String> response = post("/api/v1/org-changes/preview", body);

        assertThat(response.statusCode())
                .as("预览接口必须正常返回（阻断是业务结论，不是 HTTP 错误）")
                .isEqualTo(200);
        assertThat(response.body())
                .as("B3 R03：阻断级别必须是 BLOCK，且提示'仍有 N 人在职，只能冻结'")
                .contains("\"blocking_level\":\"BLOCK\"")
                .contains("FROZEN");
    }

    @Test
    @DisplayName("UAT-5 引导路径：同一部门改为 FROZEN → 预览不阻断")
    void freezePreviewIsNotBlocked() throws Exception {
        String body = """
                {
                  "tenant_id": "T001",
                  "change_type": "FROZEN",
                  "target_org_unit_id": "OU-WITH-30-ACTIVE",
                  "effect_date": "2024-07-01",
                  "operator_id": "OP-HR-01"
                }
                """;

        HttpResponse<String> response = post("/api/v1/org-changes/preview", body);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .as("冻结是裁决给出的替代路径，不能被同一条规则误伤")
                .doesNotContain("\"blocking_level\":\"BLOCK\"");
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
