package com.orgauth.sdk;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S5：SDK 快照对账改读 {@code current_policy_version}，过渡期双读旧字段。
 *
 * <p>覆盖两条必须成立的边界：新旧字段共存时优先用新字段；老中心缺新字段时
 * 回退到 {@code policy_version}。两条都错都会让"权限改了但 SDK 不刷新"重新出现。</p>
 */
class OrgAuthClientPolicyVersionTest {

    @Test
    @DisplayName("新旧字段共存：取 current_policy_version，并透传 policy_version_exact")
    void prefersCurrentPolicyVersion() throws Exception {
        CheckResult result = call("{\"decision\":\"ALLOW\",\"row_filters\":[],\"reason\":\"Role:R1\","
                + "\"policy_version\":\"12\",\"policy_version_exact\":false,"
                + "\"current_policy_version\":\"15\",\"decision_path\":\"FAST\"}");

        assertEquals("15", result.getPolicyVersion(), "快照对账必须用 current_policy_version");
        assertFalse(result.isPolicyVersionExact(), "本版本无版本历史表，exact 必须如实为 false");
        assertFalse(result.isDegraded());
        assertTrue(result.isAllowed());
    }

    @Test
    @DisplayName("缺 current_policy_version：回退到 policy_version（过渡双读）")
    void fallsBackToLegacyPolicyVersion() throws Exception {
        CheckResult result = call("{\"decision\":\"ALLOW\",\"row_filters\":[],\"reason\":\"Role:R1\","
                + "\"policy_version\":\"12\",\"decision_path\":\"FAST\"}");

        assertEquals("12", result.getPolicyVersion(), "老中心缺新字段时应回退旧字段，不能把版本读丢");
        assertFalse(result.isPolicyVersionExact(), "缺 exact 字段时不能臆断为精确");
    }

    private static CheckResult call(String dataJson) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/check", exchange -> {
            byte[] body = ("{\"data\":" + dataJson + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OrgAuthClient client = new OrgAuthClient(
                    "http://127.0.0.1:" + port, "T-1", Duration.ofSeconds(2));
            return client.check(Subject.of("P-1"), "order:read",
                    new ResourceRef("order", "O-1", Map.of("org_id", "ORG-1")), CheckContext.empty());
        } finally {
            server.stop(0);
        }
    }
}
