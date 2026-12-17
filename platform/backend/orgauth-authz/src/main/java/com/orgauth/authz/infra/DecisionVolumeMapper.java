package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 判定量周统计（北极星口径）：按周 × 调用方聚合 {@code authz_decision_log}。
 *
 * <p><b>为什么排除沙箱要用 {@code IS DISTINCT FROM} 而不是 {@code <>}</b>：
 * {@code client_id <> 'SANDBOX'} 对 NULL 求值为 UNKNOWN，会把"未登记调用方"整行丢掉；
 * 而口径要求 NULL 单列一行并告警。{@code IS DISTINCT FROM} 对 NULL 返回 true。</p>
 *
 * <p>周起点统一按 UTC 周一（{@code date_trunc('week', ... AT TIME ZONE 'UTC')}）切分，
 * 与 {@code created_at} 的 UTC 存储口径一致；不按数据库会话时区切，避免换机器口径漂移。</p>
 */
@Mapper
public interface DecisionVolumeMapper {

    @Select("""
            SELECT to_char(date_trunc('week', created_at AT TIME ZONE 'UTC'), 'YYYY-MM-DD') AS week,
                   client_id,
                   count(*) AS decisions
            FROM orgauth_authz.authz_decision_log
            WHERE tenant_id = #{tenantId}
              AND created_at >= #{from}
              AND client_id IS DISTINCT FROM 'SANDBOX'
            GROUP BY 1, 2
            ORDER BY 1, 2 NULLS FIRST
            """)
    List<Map<String, Object>> weeklyVolume(@Param("tenantId") String tenantId,
                                           @Param("from") Instant from);
}
