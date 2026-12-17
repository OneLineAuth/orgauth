package com.orgauth.sdk;

import java.util.Objects;

/**
 * 任职会话上下文：中心对"这次判定以哪个任职做的"的举证字段。契约 v2.0 §5。
 *
 * <p>200（含 DENY）恒有。没有它，调用方与审计无法区分"人没有权限"和
 * "人用错了任职"。{@code legalEntityId} 取任职快照，为空才继承组织法人；
 * 仍为空且维度需要法人时，中心会给 {@code LEGAL_ENTITY_UNRESOLVED:} 的 DENY。</p>
 */
public record SubjectContext(String assignmentId, String legalEntityId, String orgUnitId) {

    public SubjectContext {
        Objects.requireNonNull(assignmentId, "assignmentId 不能为空");
        if (assignmentId.isBlank()) {
            throw new IllegalArgumentException("assignmentId 不能为空白");
        }
    }
}
