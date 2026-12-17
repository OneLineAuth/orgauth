package com.orgauth.authz.api;

import com.orgauth.authz.app.RetrievalGateway;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 检索 facade（四步编排 RAG，契约 §9.3）。
 *
 * <p><b>回包只有 {@code hits[]}</b>：没有 {@code total}、没有 {@code filtered_count}、
 * 没有"因权限隐藏 N 条"——那是存在性泄漏（§9.3-二）。此处刻意不留任何计数字段，
 * 连调试用的也不留：留一个，将来就会有人填。</p>
 */
@RestController
@RequestMapping("/api/v1/ai")
public class RetrievalController {

    private static final Set<String> FORBIDDEN_FIELDS = Set.of("tenant_id", "principal", "row_filters");

    public record RetrieveRequest(String view, String query, Integer limit,
                                  Boolean allowEmptyFilters, Subject subject) {
    }

    public record Subject(String partyId, String agentId) {
    }

    private final RetrievalGateway gateway;

    public RetrievalController(RetrievalGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/retrieve")
    public ResponseEntity<ApiResponse<Map<String, Object>>> retrieve(
            @RequestBody Map<String, Object> raw) {
        String tenantId;
        try {
            tenantId = TenantContext.require();
        } catch (RuntimeException e) {
            return error(HttpStatus.UNAUTHORIZED, "未认证：缺少租户上下文");
        }
        for (String forbidden : FORBIDDEN_FIELDS) {
            if (raw != null && raw.containsKey(forbidden)) {
                return error(HttpStatus.BAD_REQUEST,
                        "body 不得包含 " + forbidden + "（过滤条件只能来自 /check 的判定结果）");
            }
        }
        if (raw == null || !(raw.get("subject") instanceof Map<?, ?> subjectMap)) {
            return error(HttpStatus.BAD_REQUEST, "body 非法：需要 subject / view");
        }
        String partyId = text(subjectMap.get("party_id"));
        String agentId = text(subjectMap.get("agent_id"));
        if (partyId == null && agentId == null) {
            return error(HttpStatus.UNAUTHORIZED, "未认证：缺少主体（subject.party_id / agent_id）");
        }
        String view = text(raw.get("view"));
        if (view == null) {
            return error(HttpStatus.BAD_REQUEST, "view 必填");
        }
        Integer limit = raw.get("limit") instanceof Number n ? n.intValue() : null;
        boolean allowEmpty = Boolean.TRUE.equals(raw.get("allow_empty_filters"))
                || Boolean.TRUE.equals(raw.get("allowEmptyFilters"));

        try {
            RetrievalGateway.Result result = gateway.retrieve(new RetrievalGateway.Command(
                    tenantId, partyId, agentId, view, text(raw.get("query")), limit, allowEmpty));
            Map<String, Object> data = new LinkedHashMap<>();
            // 只放 hits：回包结构本身就是契约的一部分
            data.put("hits", result.hits());
            return ResponseEntity.ok(ApiResponse.ok(data));
        } catch (RetrievalGateway.RetrievalException e) {
            return error(HttpStatus.valueOf(e.status()), e.reason());
        }
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static ResponseEntity<ApiResponse<Map<String, Object>>> error(HttpStatus status,
                                                                        String reason) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        return ResponseEntity.status(status)
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT, reason, data));
    }
}
