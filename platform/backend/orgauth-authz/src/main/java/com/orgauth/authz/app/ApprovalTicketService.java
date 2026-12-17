package com.orgauth.authz.app;

import com.orgauth.authz.infra.ApprovalTicketMapper;
import com.orgauth.authz.infra.ApprovalTicketRow;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * 审批工单的建单/复用/查已批（审批闸门 / 3b，契约 §5.2 / §5.3）。
 *
 * <p><b>两类"相等"必须区分</b>：
 * <ul>
 *   <li>{@code requestFingerprint}——"哪一次调用"（主体/动作/资源/组织/风险）；</li>
 *   <li>{@code paramDigest}——"带什么参数"。</li>
 * </ul>
 * 两者一起才等于"批的是这件事"：参数一变，已批工单不再命中（§5.3.6-2）。
 * 规范化函数只有一个（{@link #canonical}），避免两套拼接规则漂移。</p>
 */
@Service
public class ApprovalTicketService {

    /** 工单默认有效期：24 小时。没有过期的工单等于"一次审批永久有效"。 */
    static final Duration DEFAULT_TTL = Duration.ofHours(24);

    private final ApprovalTicketMapper mapper;
    private final ClockProvider clock;
    private final IdGenerator idGenerator;
    private final Duration ttl;

    /**
     * 生产用构造器。
     *
     * <p><b>必须显式标 {@code @Autowired}</b>：本类还有一个带 TTL 的构造器用于测试，
     * Spring 在"两个构造器且都没标注"时无法选择，会直接启动失败（真库验收时踩过一次）。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ApprovalTicketService(ApprovalTicketMapper mapper, ClockProvider clock,
                                 IdGenerator idGenerator) {
        this(mapper, clock, idGenerator, DEFAULT_TTL);
    }

    public ApprovalTicketService(ApprovalTicketMapper mapper, ClockProvider clock,
                                 IdGenerator idGenerator, Duration ttl) {
        this.mapper = mapper;
        this.clock = clock;
        this.idGenerator = idGenerator;
        this.ttl = ttl == null ? DEFAULT_TTL : ttl;
    }

    /** 一次判定的工单结果。{@code expiresAt} 与本响应里的 {@code approval_expires_at} 同源。 */
    public record Ticket(String ticketId, Instant expiresAt) {
    }

    /** 建单入参（字段多了以后用 record，避免十来个位置参数排错）。 */
    public record Request(String tenantId, String subjectPartyId, String agentId,
                          String onBehalfOf, String actionCode, String resourceType,
                          String resourceId, String orgId, String riskLevel,
                          String paramDigest, String grantRoleId,
                          String rowFiltersJson, String paramConstraintsJson) {
    }

    /**
     * 取"这次请求"的未决工单；没有就新建。
     *
     * @return {@code null} 表示"建单失败且读不到已有单"，调用方必须 fail-closed
     */
    public Ticket findOrCreate(Request request) {
        String fingerprint = fingerprint(request);
        ApprovalTicketRow existing = mapper.findPending(request.tenantId(), fingerprint);
        if (existing != null && existing.getTicketId() != null) {
            return new Ticket(existing.getTicketId(), existing.getExpiresAt());
        }

        Instant expiresAt = clock.now().plus(ttl);
        String ticketId = idGenerator.nextId();
        int inserted = mapper.insertPending(ticketId, request.tenantId(), fingerprint,
                request.paramDigest(), request.subjectPartyId(), request.agentId(),
                request.onBehalfOf(), request.actionCode(), request.resourceType(),
                request.resourceId(), request.orgId(), request.riskLevel(), expiresAt,
                request.grantRoleId(), request.rowFiltersJson(), request.paramConstraintsJson());
        if (inserted == 1) {
            return new Ticket(ticketId, expiresAt);
        }
        // 并发下被抢先建单：读回那一条（读不到就 fail-closed）
        ApprovalTicketRow raced = mapper.findPending(request.tenantId(), fingerprint);
        if (raced != null && raced.getTicketId() != null) {
            return new Ticket(raced.getTicketId(), raced.getExpiresAt());
        }
        return null;
    }

    /** 是否存在"覆盖同一指纹 + 同一参数摘要"的有效已批工单。 */
    public boolean hasApproved(String tenantId, String fingerprint, String paramDigest) {
        ApprovalTicketRow row = mapper.findApproved(tenantId, fingerprint, paramDigest);
        return row != null && row.getTicketId() != null;
    }

    // ------------------------------------------------------------------ 指纹

    /** 请求指纹 = 规范化字段的 SHA-256（契约 §5.3.6-2。**不含参数**，参数走 {@link #paramDigest}）。 */
    public static String fingerprint(Request request) {
        return sha256(canonical(request.tenantId(), request.subjectPartyId(), request.agentId(),
                request.onBehalfOf(), request.actionCode(), request.resourceType(),
                request.resourceId(), request.orgId(), request.riskLevel()));
    }

    /**
     * 参数摘要 = `context_attributes` 的规范化摘要（键字典序、`k=v`、\u001f 分隔）。
     *
     * <p>与指纹共用 {@link #canonical} 与 {@link #sha256}：两套拼接规则各写一份，
     * 迟早会出现"同一组参数算出两个摘要"的排查地狱。</p>
     */
    public static String paramDigest(Map<String, String> contextAttributes) {
        TreeMap<String, String> sorted = new TreeMap<>();
        if (contextAttributes != null) {
            contextAttributes.forEach((k, v) -> {
                if (k != null) {
                    sorted.put(k, v == null ? "" : v);
                }
            });
        }
        String[] parts = new String[sorted.size()];
        int i = 0;
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            parts[i++] = entry.getKey() + "=" + entry.getValue();
        }
        return sha256(canonical(parts));
    }

    private static String canonical(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('\u001f');
            }
            sb.append(nz(parts[i]));
        }
        return sb.toString();
    }

    private static String sha256(String canonical) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必备算法；走到这里说明运行环境被裁剪，必须显式失败而不是降级。
            throw new IllegalStateException("SHA-256 不可用，无法计算审批指纹/摘要", e);
        }
    }

    private static String nz(String value) {
        return value == null ? "-" : value;
    }
}
