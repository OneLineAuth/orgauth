package com.orgauth.org.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.ChangeAuditMapper;
import com.orgauth.org.infra.ChangeDetailMapper;
import com.orgauth.org.infra.ChangeExecutionLogMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 变更详情（G-18）：header + mappings + impact_items + 执行日志。
 *
 * <p>日志为空时 {@code logsAvailable=false}：该工单创建于 V14 之前，
 * 不得用 header 时间戳伪造步骤（契约 §2 D5）。</p>
 */
@Service
public class ChangeDetailQueryService {

    private final ChangeDetailMapper mapper;
    private final ChangeExecutionLogMapper logMapper;
    private final ChangeAuditMapper auditMapper;
    private final ObjectMapper objectMapper;
    private final int retentionDays;

    public ChangeDetailQueryService(ChangeDetailMapper mapper,
                                    ChangeExecutionLogMapper logMapper,
                                    ChangeAuditMapper auditMapper,
                                    ObjectMapper objectMapper,
                                    @Value("${orgauth.change.log-retention-days:180}") int retentionDays) {
        this.mapper = mapper;
        this.logMapper = logMapper;
        this.auditMapper = auditMapper;
        this.objectMapper = objectMapper;
        this.retentionDays = Math.max(1, retentionDays);
    }

    @Transactional(readOnly = true)
    public ChangeDetailDtos.Detail detail(String changeId) {
        String tenantId = TenantContext.require();
        Map<String, Object> header = mapper.selectHeader(tenantId, changeId);
        if (header == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "变更不存在：" + changeId);
        }

        List<ChangeDetailDtos.Mapping> mappings = new ArrayList<>();
        for (Map<String, Object> row : mapper.selectMappings(tenantId, changeId)) {
            mappings.add(new ChangeDetailDtos.Mapping(
                    str(row, "entityType"), str(row, "sourceId"), str(row, "targetId"),
                    str(row, "sourceName"), str(row, "targetName")));
        }

        List<ChangeDetailDtos.ImpactItem> items = new ArrayList<>();
        for (Map<String, Object> row : mapper.selectImpactItems(tenantId, changeId)) {
            items.add(new ChangeDetailDtos.ImpactItem(
                    str(row, "itemId"), str(row, "entityType"), str(row, "entityId"),
                    str(row, "action"), bool(row, "selected"), str(row, "blockingLevel"),
                    str(row, "reason"), jsonMap(str(row, "afterState"))));
        }

        List<ChangeDetailDtos.LogEntry> logs = new ArrayList<>();
        for (Map<String, Object> row : logMapper.selectByChange(tenantId, changeId, retentionDays)) {
            logs.add(new ChangeDetailDtos.LogEntry(
                    str(row, "logId"), str(row, "step"), str(row, "level"),
                    str(row, "message"), jsonMap(str(row, "detail")),
                    str(row, "actorId"), instant(row.get("createdAt")), "EXECUTION_LOG"));
        }
        for (Map<String, Object> row : auditMapper.selectByChange(tenantId, changeId, retentionDays)) {
            String action = str(row, "actionType");
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("action_type", action);
            detail.put("row_diff", jsonMap(str(row, "rowDiff")));
            detail.put("after_snapshot", jsonMap(str(row, "afterSnapshot")));
            logs.add(new ChangeDetailDtos.LogEntry(
                    str(row, "logId"), action, "INFO", "审计事件：" + action,
                    detail, str(row, "actorId"), instant(row.get("createdAt")), "AUDIT_LOG"));
        }
        logs.sort(Comparator
                .comparing(ChangeDetailDtos.LogEntry::createdAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ChangeDetailDtos.LogEntry::source));

        return new ChangeDetailDtos.Detail(
                str(header, "changeId"), str(header, "changeNo"), str(header, "changeType"),
                str(header, "status"), str(header, "targetOrgUnitId"), str(header, "targetOrgName"),
                str(header, "effectDate"), str(header, "operatorId"), str(header, "operatorName"),
                str(header, "parentChangeId"),
                instant(header.get("createdAt")), instant(header.get("executedAt")),
                instant(header.get("materializedAt")),
                mappings, items, logs, !logs.isEmpty());
    }

    private Map<String, Object> jsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            // 历史数据格式异常不应让详情 500；返回空对象，页面仍能看到其他段
            return Map.of();
        }
    }

    private static Instant instant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offset) {
            return offset.toInstant();
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.util.Date date) {
            return date.toInstant();
        }
        return null;
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v == null ? null : String.valueOf(v);
    }

    private static boolean bool(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return Boolean.TRUE.equals(v) || "t".equals(String.valueOf(v));
    }
}
