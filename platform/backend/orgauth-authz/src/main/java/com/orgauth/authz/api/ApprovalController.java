package com.orgauth.authz.api;

import com.orgauth.authz.app.ApprovalDecisionService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 审批回调（审批闸门b，契约 §5.3.1）。
 *
 * <p><b>第一个写接口</b>：只做协议映射，状态机与校验都在 {@link ApprovalDecisionService}。
 * 错误一律 {@code TS-COM-9001} + {@code data.reason}（不新增 {@code TS-*} 码），
 * HTTP 状态按契约 §5.3.7：404 / 403 / 409 / 500。</p>
 */
@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalController {

    private final ApprovalDecisionService decisionService;

    public ApprovalController(ApprovalDecisionService decisionService) {
        this.decisionService = decisionService;
    }

    /** 请求体（wire 名 snake_case 由全局 Jackson 策略处理）。 */
    public record DecideRequest(String decision, String decidedBy, String reason) {
    }

    @PostMapping("/{ticketId}/decide")
    public ResponseEntity<ApiResponse<Map<String, Object>>> decide(
            @PathVariable("ticketId") String ticketId,
            @RequestBody DecideRequest body) {

        ApprovalDecisionService.Result result;
        try {
            result = decisionService.decide(ticketId,
                    body == null ? null : body.decision(),
                    body == null ? null : body.decidedBy(),
                    body == null ? null : body.reason());
        } catch (ApprovalDecisionService.GrantWriteException e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR,
                    "APPROVAL_GRANT_WRITE_FAILED: 临时授权写入失败，工单保持 PENDING（可重试）");
        }

        switch (result.outcome()) {
            case APPROVED:
            case REJECTED:
                return ResponseEntity.ok(ApiResponse.ok(payload(result)));
            case NOT_FOUND:
                return error(HttpStatus.NOT_FOUND, "APPROVAL_TICKET_NOT_FOUND");
            case SELF_APPROVAL_DENIED:
                return error(HttpStatus.FORBIDDEN, "APPROVAL_SELF_APPROVAL_DENIED: 审批人不能是发起人");
            case FORBIDDEN:
                return error(HttpStatus.FORBIDDEN, result.reason());
            case EXPIRED:
                return error(HttpStatus.CONFLICT, "APPROVAL_TICKET_EXPIRED: 工单已过期，请重新调用 /check");
            case ALREADY_DECIDED:
                return error(HttpStatus.CONFLICT, result.reason());
            case INVALID_ARGUMENT:
            default:
                return error(HttpStatus.BAD_REQUEST, result.reason());
        }
    }

    private static Map<String, Object> payload(ApprovalDecisionService.Result result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ticket_id", result.ticketId());
        data.put("status", result.status());
        data.put("decided_by", result.decidedBy());
        data.put("decided_at", result.decidedAt() == null ? Instant.now() : result.decidedAt());
        data.put("grant_expires_at", result.grantExpiresAt());
        data.put("recheck_hint", "重新调用 /check（同样的 subject/action/resource/参数）即取终局结论");
        return data;
    }

    private static ResponseEntity<ApiResponse<Map<String, Object>>> error(HttpStatus status,
                                                                        String reason) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        return ResponseEntity.status(status)
                .body(ApiResponse.fail(KernelErrorCode.INVALID_ARGUMENT, reason, data));
    }
}
