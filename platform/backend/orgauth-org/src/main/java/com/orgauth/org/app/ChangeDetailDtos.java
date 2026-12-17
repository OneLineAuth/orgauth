package com.orgauth.org.app;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 变更详情响应（契约 `变更详情与执行日志_契约_v1.0.md` §4）。 */
public final class ChangeDetailDtos {

    private ChangeDetailDtos() {
    }

    public record Detail(
            String changeId,
            String changeNo,
            String changeType,
            String status,
            String targetOrgUnitId,
            String targetOrgName,
            String effectDate,
            String operatorId,
            String operatorName,
            String parentChangeId,
            Instant createdAt,
            Instant executedAt,
            Instant materializedAt,
            List<Mapping> mappings,
            List<ImpactItem> impactItems,
            List<LogEntry> logs,
            boolean logsAvailable
    ) {
    }

    public record Mapping(
            String entityType,
            String sourceId,
            String targetId,
            String sourceName,
            String targetName
    ) {
    }

    public record ImpactItem(
            String itemId,
            String entityType,
            String entityId,
            String action,
            boolean selected,
            String blockingLevel,
            String reason,
            Map<String, Object> afterState
    ) {
    }

    public record LogEntry(
            String logId,
            String step,
            String level,
            String message,
            Map<String, Object> detail,
            String actorId,
            Instant createdAt,
            /** EXECUTION_LOG（G-18 步骤）/ AUDIT_LOG（audit_log 合并） */
            String source
    ) {
    }
}
