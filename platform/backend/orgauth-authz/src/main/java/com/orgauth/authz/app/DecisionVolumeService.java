package com.orgauth.authz.app;

import com.orgauth.authz.infra.DecisionVolumeMapper;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 判定量周统计（北极星指标）。
 *
 * <p>口径三条，缺一条指标就会失真：</p>
 * <ol>
 *   <li>按 {@code client_id} 聚合，<b>排除 {@code SANDBOX}</b>（控制台沙箱不算生产调用）；</li>
 *   <li>{@code client_id IS NULL} <b>单独成行</b>，不合并、不丢弃——它代表未登记调用方，
 *       需要单列告警；</li>
 *   <li>按周切分，周起点为 UTC 周一，格式 {@code yyyy-MM-dd}。</li>
 * </ol>
 *
 * <p>SQL 已经排除沙箱；这里再防一道，是为了防止有人改 SQL 或换数据源时口径悄悄破掉——
 * 统计错误不会报错，只会让北极星"看起来达标"。</p>
 */
@Service
public class DecisionVolumeService {

    static final int DEFAULT_WEEKS = 8;
    static final int MAX_WEEKS = 52;

    private final DecisionVolumeMapper mapper;
    private final ClockProvider clock;

    public DecisionVolumeService(DecisionVolumeMapper mapper, ClockProvider clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<DecisionVolumeDtos.Row> weekly(Integer weeks) {
        String tenantId = TenantContext.require();
        int safeWeeks = normalizeWeeks(weeks);
        List<Map<String, Object>> rows = mapper.weeklyVolume(tenantId, windowStart(safeWeeks));

        List<DecisionVolumeDtos.Row> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object rawClient = row.get("client_id");
            String clientId = rawClient == null ? null : String.valueOf(rawClient);
            // 双保险：SQL 已排除，这里仍不把沙箱算进北极星
            if (CallerContext.SANDBOX.equals(clientId)) {
                continue;
            }
            out.add(new DecisionVolumeDtos.Row(
                    String.valueOf(row.get("week")),
                    clientId,
                    ((Number) row.getOrDefault("decisions", 0)).longValue()));
        }
        return out;
    }

    static int normalizeWeeks(Integer weeks) {
        if (weeks == null) {
            return DEFAULT_WEEKS;
        }
        return Math.min(Math.max(weeks, 1), MAX_WEEKS);
    }

    /** 窗口起点：当前周（UTC 周一）往前数 {@code weeks-1} 周的周一 00:00:00Z。 */
    private Instant windowStart(int weeks) {
        LocalDate thisMonday = clock.now().atZone(ZoneOffset.UTC).toLocalDate()
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        return thisMonday.minusWeeks(weeks - 1L).atStartOfDay(ZoneOffset.UTC).toInstant();
    }
}
