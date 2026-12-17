package com.orgauth.assign.app;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.assign.domain.AssignmentType;

import java.time.Instant;

/**
 * 任职的对外视图（app 层的 DTO）。
 *
 * <p><b>为什么不直接返回领域实体</b>：ArchUnit A7 禁止 api 层依赖 domain，
 * 且领域实体带 {@code columnSnapshot()} 等内部结构，直接序列化会把实现细节变成契约。
 * 转换只在 app 层发生一次。</p>
 */
public record AssignmentView(
        String assignmentId,
        String tenantId,
        int versionNo,
        String partyId,
        String orgUnitId,
        String positionId,
        String orgNature,
        String legalEntityId,
        boolean primary,
        AssignmentType assignmentType,
        String recordStatus,
        Instant validFrom,
        Instant validTo,
        Instant transactionFrom,
        boolean current
) {

    public static AssignmentView of(Assignment a) {
        return new AssignmentView(
                a.getId(),
                a.getTenantId(),
                a.getVersionNo(),
                a.getPartyId(),
                a.getOrgUnitId(),
                a.getPositionId(),
                a.getOrgNature(),
                a.getLegalEntityId(),
                a.isPrimary(),
                a.getAssignmentType(),
                a.getRecordStatus() == null ? null : a.getRecordStatus().name(),
                a.getValidFrom(),
                // 库里用 'infinity'::timestamptz 表示"至今"，JDBC 侧映射成 Instant.MAX。
                // 但契约 §2 明确规定 valid_to 为 null 表示"至今" —— 直接把 Instant.MAX 序列化出去，
                // 前端会拿到 "+1000000000-12-31" 这种字符串，日期控件和比较逻辑都会炸。
                // 所以在 app 层做这一次归一，外部契约保持 null。
                finiteOrNull(a.getValidTo()),
                a.getTransactionFrom(),
                a.getRecordStatus() == com.orgauth.common.temporal.RecordStatus.ACTIVE);
    }

    /** Postgres 的 infinity 经 JDBC 映射后是 {@link Instant#MAX}（或 null），对外一律归一成 null。 */
    private static Instant finiteOrNull(Instant value) {
        if (value == null) {
            return null;
        }
        return value.isAfter(Instant.parse("9999-12-31T23:59:59Z")) ? null : value;
    }
}
