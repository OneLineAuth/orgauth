package com.orgauth.authz.api;

import com.orgauth.authz.app.QuotaConsumeService;
import com.orgauth.authz.app.QuotaWindow;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 配额扣减（配额，契约 §5.4.6）。
 *
 * <p><b>这是写接口，五个必须守住的点</b>：</p>
 * <ol>
 *   <li><b>tenant 只从认证态取、principal 只从请求主体推导</b>：body 里出现
 *       {@code tenant_id} / {@code principal} 一律 400（不"忽略"——忽略会让人以为生效了）。
 *       允许 body 指定 principal，等于"谁都能扣别人的额度"。</li>
 *   <li><b>幂等键只由 {@code (tenant_id, request_id)} 组成</b>：不加 agent 前缀之类，
 *       否则同一逻辑调用换个 agent 就是新键，幂等失效。</li>
 *   <li><b>超限与未配置是两个不同的 409，前缀不合并</b>：处置完全不同
 *       （"等等再来" vs "去找人配规则"）。</li>
 *   <li><b>只回本次结果快照</b>（used_after / remaining_after / window_kind / window_end），
 *       不回"当前"值——那会随并发变化，与首次结果冲突。</li>
 *   <li><b>不做授权判定</b>（v1 不要求 {@code quota:consume} 权限，避免"判定链里调判定"）；
 *       但必须有合法主体，未认证 → 401。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/v1/quotas")
public class QuotaController {

    /** body 里出现这些字段直接 400（不忽略）。 */
    private static final Set<String> FORBIDDEN_FIELDS = Set.of("tenant_id", "principal");

    public record ConsumeRequest(String requestId, Subject subject, String actionCode,
                                 String toolName, String windowKind, Long amount) {
    }

    public record Subject(String partyId, String agentId) {
    }

    private final QuotaConsumeService consumeService;
    private final ClockProvider clock;

    public QuotaController(QuotaConsumeService consumeService, ClockProvider clock) {
        this.consumeService = consumeService;
        this.clock = clock;
    }

    @PostMapping("/consume")
    public ResponseEntity<ApiResponse<Map<String, Object>>> consume(@RequestBody Map<String, Object> raw) {
        // ① 未认证 → 401（不是 400）：租户来自认证态
        String tenantId;
        try {
            tenantId = TenantContext.require();
        } catch (RuntimeException e) {
            return error(HttpStatus.UNAUTHORIZED, "未认证：缺少租户上下文");
        }
        // ① 禁止 body 指定 tenant / principal（不忽略，直接拒）
        for (String forbidden : FORBIDDEN_FIELDS) {
            if (raw != null && raw.containsKey(forbidden)) {
                return error(HttpStatus.BAD_REQUEST,
                        "body 不得包含 " + forbidden + "（tenant 取认证态、principal 由 subject 推导）");
            }
        }
        ConsumeRequest body = toRequest(raw);
        if (body == null || body.subject() == null) {
            return error(HttpStatus.BAD_REQUEST, "body 非法：需要 request_id / subject / action_code / amount");
        }
        // ② request_id 必填、非空白、≤128（幂等键只由 tenant + request_id 组成）
        String requestId = trimToNull(body.requestId());
        if (requestId == null || requestId.length() > 128) {
            return error(HttpStatus.BAD_REQUEST, "request_id 必填且不超过 128 字符");
        }
        // ① principal = agent_id 优先，否则 party_id（与 §5.4.1 同一规则）
        String partyId = trimToNull(body.subject().partyId());
        String agentId = trimToNull(body.subject().agentId());
        String principal = agentId != null ? agentId : partyId;
        if (principal == null) {
            return error(HttpStatus.UNAUTHORIZED, "未认证：缺少主体（subject.party_id / agent_id）");
        }
        if (body.amount() == null) {
            return error(HttpStatus.BAD_REQUEST, "amount 必填");
        }
        if (body.actionCode() != null && body.actionCode().startsWith("tool:")
                && (body.toolName() == null || body.toolName().isBlank())) {
            return error(HttpStatus.BAD_REQUEST, "tool 维度的动作必须带 tool_name");
        }

        QuotaConsumeService.Result result = consumeService.consume(tenantId, requestId, principal,
                body.actionCode(), body.toolName(), body.windowKind(), body.amount());

        switch (result.outcome()) {
            case CONSUMED:
                return ResponseEntity.ok(ApiResponse.ok(payload(body, requestId, result)));
            case EXCEEDED:
                return error(HttpStatus.CONFLICT, result.reason());
            case NOT_CONFIGURED:
                return error(HttpStatus.CONFLICT, result.reason());
            case INVALID:
            default:
                return error(HttpStatus.BAD_REQUEST, result.reason());
        }
    }

    /** 只回本次结果快照（契约 §5.4.6-4），不回"当前"值。 */
    private Map<String, Object> payload(ConsumeRequest body, String requestId,
                                        QuotaConsumeService.Result result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("request_id", requestId);
        data.put("consumed", true);
        data.put("used_after", result.used());
        data.put("remaining_after", result.remaining());
        // 契约 §5.4.6：窗口取**本次结果**（正常扣减=本次窗口；重放=首次流水的窗口）。
        // 只有 Result 里没有窗口时（失败分支）才回退到本次请求计算。
        String kind = result.windowKind() != null
                ? result.windowKind()
                : QuotaWindow.normalize(body.windowKind());
        Instant start = result.windowStart() != null
                ? result.windowStart()
                : QuotaWindow.start(kind, clock.now());
        data.put("window_kind", kind);
        data.put("window_end", QuotaWindow.end(kind, start));
        return data;
    }

    @SuppressWarnings("unchecked")
    private static ConsumeRequest toRequest(Map<String, Object> raw) {
        if (raw == null) {
            return null;
        }
        try {
            Object subjectRaw = raw.get("subject");
            Subject subject = null;
            if (subjectRaw instanceof Map<?, ?> map) {
                subject = new Subject((String) map.get("party_id"), (String) map.get("agent_id"));
            }
            Object amount = raw.get("amount");
            return new ConsumeRequest(
                    (String) raw.get("request_id"), subject,
                    (String) raw.get("action_code"), (String) raw.get("tool_name"),
                    (String) raw.get("window_kind"),
                    amount == null ? null : ((Number) amount).longValue());
        } catch (RuntimeException e) {
            return null;
        }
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
