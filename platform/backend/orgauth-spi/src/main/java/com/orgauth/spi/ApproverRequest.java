package com.orgauth.spi;

import java.time.Instant;

/**
 * {@link ApproverResolver} 的输入：业务单据 + 动作 + 时点。
 *
 * <p>{@code maxCandidates} 是硬上限：超出必须截断并标记（ADR-014 E3），
 * 不允许静默返回上万人的候选列表。</p>
 */
public record ApproverRequest(
        String tenantId,
        SubjectContext subject,
        ResourceRef resource,
        String action,
        Instant asOf,
        int maxCandidates
) {

    public ApproverRequest {
        maxCandidates = maxCandidates <= 0 ? 100 : maxCandidates;
    }
}
