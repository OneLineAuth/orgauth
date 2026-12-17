package com.orgauth.org.app;

import com.orgauth.org.infra.ChangeEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 24h 未物化告警查询（TD-007 之后新增的物化可靠性能力）。
 *
 * <p>只读；租户上下文必须由调用方在进入本方法前设置（HTTP 过滤器或调度器）。</p>
 */
@Service
public class ChangeStaleQueryService {

    private final ChangeEventMapper mapper;

    public ChangeStaleQueryService(ChangeEventMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public List<StaleChange> load(String tenantId, int hours) {
        int safeHours = Math.min(24 * 30, Math.max(1, hours));
        return mapper.selectStaleChanges(tenantId, safeHours).stream()
                .map(ChangeStaleQueryService::toRow)
                .toList();
    }

    private static StaleChange toRow(Map<String, Object> row) {
        return new StaleChange(
                str(row, "changeId"),
                str(row, "changeNo"),
                str(row, "changeType"),
                str(row, "targetOrgUnitId"),
                str(row, "targetOrgName"),
                str(row, "effectDate"),
                instant(row, "executedAt"),
                instant(row, "materializingAt"),
                intValue(row, "hoursOverdue"));
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static Instant instant(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v instanceof Instant i) return i;
        if (v instanceof java.sql.Timestamp ts) return ts.toInstant();
        return null;
    }

    private static int intValue(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v instanceof Number n) return n.intValue();
        return 0;
    }

    public record StaleChange(String changeId, String changeNo, String changeType,
                              String targetOrgUnitId, String targetOrgName,
                              String effectDate, Instant executedAt, Instant materializingAt,
                              int hoursOverdue) {
    }
}
