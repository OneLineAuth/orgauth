package com.orgauth.authz.app;

import com.orgauth.authz.infra.ToolExecutionMapper;
import com.orgauth.authz.infra.ToolExecutionRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * 执行台账读写（四步编排，契约 §9.1）。
 *
 * <p><b>为什么需要它</b>：§5.4.6 的幂等只覆盖"额度不重复扣"。同一 {@code request_id}
 * 重放时若网关照旧执行，副作用会发生两次（邮件发两封）。台账是"副作用只发生一次"的唯一依据。</p>
 *
 * <p><b>冲突不是错误</b>：{@link #reserve} 返回"已存在"时，调用方必须读回并按其状态处理
 * （SUCCEEDED → 返回首次结果；RESERVED → 409 IN_DOUBT；FAILED → 409 ALREADY_FAILED）。</p>
 */
@Service
public class ToolExecutionStore {

    /** 预占超时：默认 5 分钟（契约 §9.1-三）。超时后仍报 IN_DOUBT，不自动重执。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

    /** 结果上限 64 KB；超限只置 result_omitted，不存结果体。 */
    static final int MAX_RESULT_BYTES = 64 * 1024;

    /** 预占结果：{@code created=false} 表示这个 request_id 已存在。 */
    public record Reservation(boolean created, ToolExecutionRow existing) {
    }

    private final ToolExecutionMapper mapper;
    private final Duration timeout;

    /** 生产用构造器：两个构造器时必须显式标注，否则 Spring 无法选择（同 ApprovalTicketService 的教训）。 */
    @org.springframework.beans.factory.annotation.Autowired
    public ToolExecutionStore(ToolExecutionMapper mapper) {
        this(mapper, DEFAULT_TIMEOUT);
    }

    public ToolExecutionStore(ToolExecutionMapper mapper, Duration timeout) {
        this.mapper = mapper;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
    }

    /**
     * 预占（必须先于执行）。
     *
     * @return {@code created=true} 表示可以继续执行；{@code false} 时 {@code existing}
     *         是已有记录，调用方按其状态处理
     */
    @Transactional
public Reservation reserve(String tenantId, String requestId, String toolName,
                               String actionCode, String principal, String approvalTicketId,
                               Long quotaUsedAfter) {
        int inserted = mapper.reserve(tenantId, requestId, toolName, actionCode, principal,
                approvalTicketId, quotaUsedAfter);
        if (inserted == 1) {
            return new Reservation(true, null);
        }
        return new Reservation(false, mapper.find(tenantId, requestId));
    }

    /** 标记成功；结果超 64 KB 时置 result_omitted（重放只回 replayed=true）。 */
    @Transactional
public void markSucceeded(String tenantId, String requestId, String resultJson) {
        boolean omitted = resultJson != null
                && resultJson.getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES;
        mapper.markSucceeded(tenantId, requestId, omitted ? null : resultJson, omitted);
    }

    /** 标记失败：只存"类名 + 消息"的摘要，不存堆栈。 */
    @Transactional
public void markFailed(String tenantId, String requestId, Throwable error) {
        mapper.markFailed(tenantId, requestId, digest(error));
    }

    @Transactional(readOnly = true)
public ToolExecutionRow find(String tenantId, String requestId) {
        return mapper.find(tenantId, requestId);
    }

    /** 预占是否已超时（超时后仍报 IN_DOUBT，交人工核查，不自动重执）。 */
    public boolean isTimedOut(ToolExecutionRow row, Instant now) {
        return row == null || row.getCreatedAt() == null
                || !now.isBefore(row.getCreatedAt().plus(timeout));
    }

    @Transactional(readOnly = true)
public boolean toolIsActive(String tenantId, String toolName) {
        return mapper.countActiveTool(tenantId, toolName) > 0;
    }

    static String digest(Throwable error) {
        if (error == null) {
            return "UNKNOWN";
        }
        String text = error.getClass().getName() + ":" + (error.getMessage() == null ? "" : error.getMessage());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必备算法；退化时用类名+长度的稳定摘要，仍不存堆栈
            return error.getClass().getSimpleName() + ":" + text.length();
        }
    }
}
