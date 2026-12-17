package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.ToolExecutionRow;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 工具网关的四步编排（四步编排，契约 §9.1）。
 *
 * <pre>
 *   /check → (ALLOW 才继续) → consume → (成功才继续) → 执行副作用 → 写执行记录
 * </pre>
 *
 * <p><b>四步写死在本方法里，不暴露给调用方组合</b>（H1）：拆开就一定有人只调 {@code /check}
 * 就执行——那等于没有配额。</p>
 *
 * <p><b>幂等 ≠ 幂等执行</b>：{@code consume} 只保证额度不重复扣；副作用只发生一次靠
 * {@link ToolExecutionStore} 的预占/回读。冲突不是错误，按台账状态回放或报 DOUBT。</p>
 */
@Service
public class GuardedToolInvoker {

    /** 网关自己的结论（与上游 decision 区分：上游的 DENY/APPROVAL 是透传）。 */
    public enum Outcome {
        EXECUTED, REPLAYED, DENIED, APPROVAL_REQUIRED, QUOTA_REJECTED,
        NOT_REGISTERED, IN_DOUBT, ALREADY_FAILED, EXECUTION_FAILED, INVALID
    }

    public record Command(String tenantId, String toolName, String requestId,
                          String partyId, String agentId, String actionCode,
                          Map<String, Object> input) {
    }

    /** 回包：{@code status} 是 HTTP 状态码，{@code body} 直接序列化给调用方。 */
    public record Result(Outcome outcome, int httpStatus, String reason,
                         Long usedAfter, Long remainingAfter, Object payload, boolean replayed) {
    }

    private final AuthorizationAppService authorizationService;
    private final QuotaConsumeService quotaConsumeService;
    private final ToolExecutionStore store;
    private final ToolHandlerRegistry registry;
    private final ObjectMapper objectMapper;
    private final ClockProvider clock;

    public GuardedToolInvoker(AuthorizationAppService authorizationService,
                              QuotaConsumeService quotaConsumeService,
                              ToolExecutionStore store, ToolHandlerRegistry registry,
                              ObjectMapper objectMapper, ClockProvider clock) {
        this.authorizationService = authorizationService;
        this.quotaConsumeService = quotaConsumeService;
        this.store = store;
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public Result invoke(Command cmd) {
        // ① 参数与工具目录（先查目录再判定，避免对未登记工具做无谓判定）
        if (cmd.requestId() == null || cmd.requestId().isBlank()
                || cmd.requestId().length() > 128) {
            return new Result(Outcome.INVALID, 400, "request_id 必填且不超过 128 字符",
                    null, null, null, false);
        }
        ToolHandler handler = registry.find(cmd.toolName());
        if (handler == null || !store.toolIsActive(cmd.tenantId(), cmd.toolName())) {
            return new Result(Outcome.NOT_REGISTERED, 404,
                    "TOOL_NOT_REGISTERED: " + cmd.toolName(), null, null, null, false);
        }

        // ② 台账先行：已有记录就按状态回放/报冲突（不再判定、不再扣减、不再执行）
        Result existing = existingOutcome(cmd);
        if (existing != null) {
            return existing;
        }

        // ③ /check（上游三态：DENY / REQUIRE_APPROVAL / ALLOW；未知一律按 DENY）
        CheckDtos.Response decision = authorizationService.check(checkRequest(cmd));
        String decisionValue = decision == null ? null : decision.decision();
        if ("DENY".equals(decisionValue)) {
            return new Result(Outcome.DENIED, 200, decision.reason(), null, null, null, false);
        }
        if ("REQUIRE_APPROVAL".equals(decisionValue)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("decision", "REQUIRE_APPROVAL");
            data.put("approval_ticket_id", decision.approvalTicketId());
            data.put("approval_expires_at", decision.approvalExpiresAt());
            data.put("reason", decision.reason());
            return new Result(Outcome.APPROVAL_REQUIRED, 200, decision.reason(), null, null, data,
                    false);
        }
        if (!"ALLOW".equals(decisionValue)) {
            // 契约 §9.1-一：未知 decision 一律按 DENY（不能当成放行）
            return new Result(Outcome.DENIED, 200,
                    "UNKNOWN_DECISION: " + decisionValue, null, null, null, false);
        }

        // ④ consume（失败即不执行、不落账；原样透传上游 409 与 reason）
        // 不写死窗口：传 null 让服务端按与 /check 相同的规则解析（契约 §5.4.12）
        String windowKind = null;
        QuotaConsumeService.Result consumed = quotaConsumeService.consume(cmd.tenantId(),
                cmd.requestId(), principal(cmd), cmd.actionCode(), cmd.toolName(),
                windowKind, 1);
        if (consumed.outcome() == QuotaConsumeService.Outcome.EXCEEDED
                || consumed.outcome() == QuotaConsumeService.Outcome.NOT_CONFIGURED) {
            return new Result(Outcome.QUOTA_REJECTED, 409, consumed.reason(), null, null, null,
                    false);
        }
        if (consumed.outcome() != QuotaConsumeService.Outcome.CONSUMED) {
            return new Result(Outcome.INVALID, 400, consumed.reason(), null, null, null, false);
        }

        // ⑤ 预占（必须先于执行写入）；并发下被别人抢先 → 按台账状态处理
        ToolExecutionStore.Reservation reservation = store.reserve(cmd.tenantId(), cmd.requestId(),
                cmd.toolName(), cmd.actionCode(), principal(cmd), null, consumed.used());
        if (!reservation.created()) {
            Result raced = outcomeOfRow(reservation.existing());
            return raced != null ? raced : existingOutcome(cmd);
        }

        // ⑥ 执行 + 落账
        try {
            Object result = handler.invoke(new ToolHandler.InvocationContext(cmd.tenantId(),
                    cmd.requestId(), cmd.toolName(), principal(cmd), cmd.input(),
                    consumed.used()));
            store.markSucceeded(cmd.tenantId(), cmd.requestId(), toJson(result));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("tool", cmd.toolName());
            data.put("request_id", cmd.requestId());
            data.put("used_after", consumed.used());
            data.put("remaining_after", consumed.remaining());
            data.put("result", result);
            return new Result(Outcome.EXECUTED, 200, null, consumed.used(), consumed.remaining(),
                    data, false);
        } catch (Exception e) {
            store.markFailed(cmd.tenantId(), cmd.requestId(), e);
            return new Result(Outcome.EXECUTION_FAILED, 500,
                    "TOOL_EXECUTION_FAILED: " + cmd.toolName(), consumed.used(),
                    consumed.remaining(), null, false);
        }
    }

    /** 已有台账记录时的回放/冲突结论；无记录返回 null。 */
    private Result existingOutcome(Command cmd) {
        return outcomeOfRow(store.find(cmd.tenantId(), cmd.requestId()));
    }

    private Result outcomeOfRow(ToolExecutionRow row) {
        if (row == null) {
            return null;
        }
        String status = row.getStatus();
        if (ToolExecutionRow.SUCCEEDED.equals(status)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("tool", row.getToolName());
            data.put("request_id", row.getRequestId());
            data.put("replayed", true);
            data.put("used_after", row.getQuotaUsedAfter());
            // 契约 §5.4.6：幂等 = 两次回包逐字段相同。台账只记了 used_after，
            // remaining_after 取**首次流水**（不重算：并发下桶现值会变，重算就等于两次回包不一致）。
            Long remainingAfter = firstRemainingAfter(row);
            if (remainingAfter != null) {
                data.put("remaining_after", remainingAfter);
            }
            if (!row.isResultOmitted() && row.getResultJson() != null) {
                data.put("result", fromJson(row.getResultJson()));
            }
            return new Result(Outcome.REPLAYED, 200, null, row.getQuotaUsedAfter(), remainingAfter,
                    data, true);
        }
        if (ToolExecutionRow.FAILED.equals(status)) {
            return new Result(Outcome.ALREADY_FAILED, 409,
                    "TOOL_EXECUTION_ALREADY_FAILED: " + row.getToolName(), null, null, null, false);
        }
        // RESERVED：无论是否超时都报 IN_DOUBT（超时也不自动重执，契约 §9.1-三）
        return new Result(Outcome.IN_DOUBT, 409,
                "TOOL_EXECUTION_IN_DOUBT: " + row.getToolName(), null, null, null, false);
    }

    /** 首次扣减流水里的 remaining；流水缺失时返回 null（不猜、不补 0）。 */
    private Long firstRemainingAfter(ToolExecutionRow row) {
        QuotaConsumeService.Result first =
                quotaConsumeService.findConsumed(row.getTenantId(), row.getRequestId());
        return first == null ? null : first.remaining();
    }

    private CheckDtos.Request checkRequest(Command cmd) {
        Map<String, String> attrs = new LinkedHashMap<>();
        if (cmd.input() != null) {
            cmd.input().forEach((k, v) -> attrs.put(k, v == null ? null : String.valueOf(v)));
        }
        // on_behalf_of 只在有 agent_id 时给（否则是"只声明代表谁、不声明谁在代表"，会被 400 拒）
        CheckDtos.Subject subject = new CheckDtos.Subject(cmd.partyId(), null,
                cmd.agentId(),
                cmd.agentId() == null || cmd.agentId().isBlank() ? null : cmd.partyId());
        return new CheckDtos.Request(cmd.tenantId(), subject, null, cmd.actionCode(),
                new CheckDtos.Resource("tool", cmd.toolName(), attrs),
                new CheckDtos.Context(null, null, null));
    }

    /** principal：agent_id 优先，否则 party_id（与 §5.4.1 同一规则）。 */
    static String principal(Command cmd) {
        return cmd.agentId() != null && !cmd.agentId().isBlank() ? cmd.agentId() : cmd.partyId();
    }

    private String toJson(Object value) {
        try {
            return value == null ? null : objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private Object fromJson(String json) {
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }
}
