package com.orgauth.authz.api;

import com.orgauth.authz.app.GuardedToolInvoker;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 工具网关 facade（四步编排，契约 §9.1 / 提示词 T5-5）。
 *
 * <p>两条与 {@code consume} 一致的拒法：</p>
 * <ul>
 *   <li>{@code request_id} 必填（契约 H2：网关不得自己生成，否则重试换新键、幂等失效）；</li>
 *   <li>body 不得包含 {@code tenant_id} / {@code principal}（tenant 取认证态、principal 由主体推导）。</li>
 * </ul>
 *
 * <p>状态码沿用上游：{@code /check} 恒 200；{@code consume} 的 409 就是 409；
 * 只有网关自己的失败（未登记 / 台账冲突 / 执行异常）用 §7.1 登记的 {@code TOOL_} 前缀。</p>
 */
@RestController
@RequestMapping("/api/v1/ai/tools")
public class ToolInvokeController {

    private static final Set<String> FORBIDDEN_FIELDS = Set.of("tenant_id", "principal");

    public record InvokeRequest(String requestId, Subject subject, String actionCode,
                                Map<String, Object> input) {
    }

    public record Subject(String partyId, String agentId) {
    }

    private final GuardedToolInvoker invoker;

    public ToolInvokeController(GuardedToolInvoker invoker) {
        this.invoker = invoker;
    }

    @PostMapping("/{tool}/invoke")
    public ResponseEntity<ApiResponse<Map<String, Object>>> invoke(
            @PathVariable("tool") String tool, @RequestBody Map<String, Object> raw) {
        String tenantId;
        try {
            tenantId = TenantContext.require();
        } catch (RuntimeException e) {
            return error(HttpStatus.UNAUTHORIZED, "未认证：缺少租户上下文");
        }
        for (String forbidden : FORBIDDEN_FIELDS) {
            if (raw != null && raw.containsKey(forbidden)) {
                return error(HttpStatus.BAD_REQUEST,
                        "body 不得包含 " + forbidden + "（tenant 取认证态、principal 由 subject 推导）");
            }
        }
        InvokeRequest body = toRequest(raw);
        if (body == null || body.subject() == null) {
            return error(HttpStatus.BAD_REQUEST, "body 非法：需要 request_id / subject / input");
        }
        String partyId = trimToNull(body.subject().partyId());
        String agentId = trimToNull(body.subject().agentId());
        if (partyId == null && agentId == null) {
            return error(HttpStatus.UNAUTHORIZED, "未认证：缺少主体（subject.party_id / agent_id）");
        }

        GuardedToolInvoker.Result result = invoker.invoke(new GuardedToolInvoker.Command(
                tenantId, tool, trimToNull(body.requestId()), partyId, agentId,
                body.actionCode() == null || body.actionCode().isBlank() ? "tool:call"
                        : body.actionCode(),
                body.input()));

        if (result.outcome() == GuardedToolInvoker.Outcome.EXECUTED
                || result.outcome() == GuardedToolInvoker.Outcome.REPLAYED) {
            return ResponseEntity.ok(ApiResponse.ok(asMap(result)));
        }
        if (result.outcome() == GuardedToolInvoker.Outcome.DENIED
                || result.outcome() == GuardedToolInvoker.Outcome.APPROVAL_REQUIRED) {
            // 上游 /check 恒 200：判定结论原样带回，不改写 reason、不换状态码
            return ResponseEntity.ok(ApiResponse.ok(asMap(result)));
        }
        return error(HttpStatus.valueOf(result.httpStatus()), result.reason());
    }

    private static Map<String, Object> asMap(GuardedToolInvoker.Result result) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (result.payload() instanceof Map<?, ?> map) {
            map.forEach((k, v) -> data.put(String.valueOf(k), v));
        }
        data.put("decision", result.outcome() == GuardedToolInvoker.Outcome.DENIED ? "DENY"
                : result.outcome() == GuardedToolInvoker.Outcome.APPROVAL_REQUIRED
                ? "REQUIRE_APPROVAL" : "ALLOW");
        if (result.reason() != null) {
            data.put("reason", result.reason());
        }
        data.put("used_after", result.usedAfter());
        data.put("remaining_after", result.remainingAfter());
        data.put("replayed", result.replayed());
        return data;
    }

    private static InvokeRequest toRequest(Map<String, Object> raw) {
        if (raw == null) {
            return null;
        }
        Subject subject = null;
        if (raw.get("subject") instanceof Map<?, ?> map) {
            subject = new Subject((String) map.get("party_id"), (String) map.get("agent_id"));
        }
        Map<String, Object> input = null;
        if (raw.get("input") instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            input = copy;
        }
        return new InvokeRequest((String) raw.get("request_id"), subject,
                (String) raw.get("action_code"), input);
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static ResponseEntity<ApiResponse<Map<String, Object>>> error(HttpStatus status,
                                                                        String reason) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        return ResponseEntity.status(status)
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT, reason, data));
    }
}
