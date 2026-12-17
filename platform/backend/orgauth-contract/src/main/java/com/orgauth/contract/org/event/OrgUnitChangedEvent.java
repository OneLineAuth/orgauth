package com.orgauth.contract.org.event;

import java.time.Instant;

/**
 * 组织变更领域事件（outbox 载荷）。
 *
 * <p>为什么要带 entityVersion：冻结包 U14 的幂等键是
 * {@code (aggregate_id, event_type, payload->>'entity_version')}，
 * 没有版本号就无法在消费端去重。这也是为什么 version_no 必须由系统维护、且单调递增。
 *
 * <p>为什么事件里放的是"差值 + 生效时点"而不是整行快照：
 * 消费端（如 authz 的权限快照重建）需要知道"从哪一刻起按新结构算"，
 * 只给快照会让它在乱序投递时无法判断新旧。整行快照留给 {org_structure_version} 去做。
 */
public record OrgUnitChangedEvent(
        String eventId,
        String tenantId,
        String orgUnitId,
        int entityVersion,
        String changeType,
        Instant effectiveFrom,
        Instant occurredAt,
        String operatorId
) {

    public static final String CHANGE_CREATED = "ORG_UNIT_CREATED";
    public static final String CHANGE_RENAMED = "ORG_UNIT_UPDATED";
    public static final String CHANGE_DISSOLVED = "ORG_UNIT_DISSOLVED";
}
