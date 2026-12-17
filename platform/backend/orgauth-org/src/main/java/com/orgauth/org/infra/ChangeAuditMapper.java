package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 变更时间线合并用的审计查询（TD-007 日志收口的一部分）。
 *
 * <p>只取 {@code entity_type='ORG_CHANGE'} 且 entity_id = changeId 的行；
 * 组织单元级的审计仍留在 audit_log 自己的页面，不混进变更时间线。</p>
 */
@Mapper
public interface ChangeAuditMapper {

    @Select("""
            SELECT log_id        AS "logId",
                   action_type   AS "actionType",
                   operator_id   AS "actorId",
                   row_diff::text AS "rowDiff",
                   after_snapshot::text AS "afterSnapshot",
                   created_at    AS "createdAt"
            FROM orgauth_core.audit_log
            WHERE tenant_id = #{tenantId}
              AND entity_type = 'ORG_CHANGE'
              AND entity_id = #{changeId}
              AND created_at >= now() - make_interval(days => #{retentionDays})
            ORDER BY created_at, log_id
            LIMIT 200
            """)
    List<Map<String, Object>> selectByChange(@Param("tenantId") String tenantId,
                                             @Param("changeId") String changeId,
                                             @Param("retentionDays") int retentionDays);
}
