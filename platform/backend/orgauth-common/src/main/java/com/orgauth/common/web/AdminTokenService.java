package com.orgauth.common.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

/**
 * 本地管理员 Token：base64url(payload).base64url(HMAC-SHA256)。
 *
 * <p>只用于 local fallback；gateway 模式由网关负责认证。
 * Token 里只放 tenant/party/role/exp，不放业务权限。</p>
 */
public class AdminTokenService {

    private final ObjectMapper objectMapper;
    private final byte[] secret;

    public AdminTokenService(ObjectMapper objectMapper, String secret) {
        this.objectMapper = objectMapper;
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
    }

    public String issue(String tenantId, String partyId, String role, long ttlSeconds) {
        if (secret.length == 0) {
            throw new IllegalStateException("本地管理员 Token 未配置密钥（ORGAUTH_ADMIN_TOKEN_SECRET）");
        }
        try {
            long exp = Instant.now().getEpochSecond() + ttlSeconds;
            String payload = objectMapper.writeValueAsString(new Payload(tenantId, partyId, role, exp));
            String body = b64(payload.getBytes(StandardCharsets.UTF_8));
            String sig = b64(sign(body));
            return body + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("签发管理员 Token 失败", e);
        }
    }

    public Claims verify(String token) {
        if (token == null || token.isBlank()) return null;
        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1) return null;
        String body = token.substring(0, dot);
        String sig = token.substring(dot + 1);
        try {
            byte[] expected = sign(body);
            byte[] actual = Base64.getUrlDecoder().decode(sig);
            if (!MessageDigest.isEqual(expected, actual)) return null;
            JsonNode node = objectMapper.readTree(Base64.getUrlDecoder().decode(body));
            long exp = node.path("exp").asLong();
            if (exp <= Instant.now().getEpochSecond()) return null;
            // 全局 ObjectMapper 是 SNAKE_CASE；兼容 camelCase 的手工 Token
            String tenant = text(node, "tenant_id", "tenantId");
            String party = text(node, "party_id", "partyId");
            if (tenant == null || party == null) return null;
            return new Claims(tenant, party, node.path("role").asText("operator"), exp);
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(JsonNode node, String snake, String camel) {
        JsonNode v = node.get(snake);
        if (v == null || v.isNull()) v = node.get(camel);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public record Claims(String tenantId, String partyId, String role, long expiresAt) {
    }

    private record Payload(String tenantId, String partyId, String role, long exp) {
    }
}
