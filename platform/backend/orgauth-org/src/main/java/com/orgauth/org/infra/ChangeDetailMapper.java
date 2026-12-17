package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 变更详情（G-18）：header / mappings / impact_items。
 * 日志在 {@link ChangeExecutionLogMapper}。
 */
@Mapper
public interface ChangeDetailMapper {

    @Select("""
            SELECT e.change_id          AS "changeId",
                   e.change_no          AS "changeNo",
                   e.change_type        AS "changeType",
                   e.status             AS "status",
                   e.target_org_unit_id AS "targetOrgUnitId",
                   o.org_name           AS "targetOrgName",
                   e.effect_date::text  AS "effectDate",
                   e.operator_id        AS "operatorId",
                   COALESCE(p.name, e.operator_id) AS "operatorName",
                   e.parent_change_id   AS "parentChangeId",
                   e.created_at         AS "createdAt",
                   e.executed_at        AS "executedAt",
                   e.materialized_at    AS "materializedAt"
            FROM orgauth_org.org_change_event e
            LEFT JOIN LATERAL (
                SELECT org_name FROM orgauth_org.org_unit
                WHERE tenant_id = e.tenant_id AND org_unit_id = e.target_org_unit_id
                  AND transaction_to = 'infinity'::timestamptz
                ORDER BY version_no DESC LIMIT 1
            ) o ON TRUE
            LEFT JOIN orgauth_core.party p
              ON p.tenant_id = e.tenant_id AND p.party_id = e.operator_id
            WHERE e.tenant_id = #{tenantId} AND e.change_id = #{changeId}
            """)
    Map<String, Object> selectHeader(@Param("tenantId") String tenantId,
                                     @Param("changeId") String changeId);

    @Select("""
            SELECT cm.entity_type AS "entityType",
                   cm.source_id   AS "sourceId",
                   cm.target_id   AS "targetId",
                   so.org_name    AS "sourceName",
                   tp.org_name    AS "targetName"
            FROM orgauth_org.org_change_mapping cm
            LEFT JOIN LATERAL (
                SELECT org_name FROM orgauth_org.org_unit
                WHERE tenant_id = cm.tenant_id AND org_unit_id = cm.source_id
                  AND transaction_to = 'infinity'::timestamptz
                ORDER BY version_no DESC LIMIT 1
            ) so ON TRUE
            LEFT JOIN LATERAL (
                SELECT org_name FROM orgauth_org.org_unit
                WHERE tenant_id = cm.tenant_id AND org_unit_id = cm.target_id
                  AND transaction_to = 'infinity'::timestamptz
                ORDER BY version_no DESC LIMIT 1
            ) tp ON TRUE
            WHERE cm.tenant_id = #{tenantId} AND cm.change_id = #{changeId}
            ORDER BY cm.entity_type, cm.source_id, cm.target_id
            """)
    List<Map<String, Object>> selectMappings(@Param("tenantId") String tenantId,
                                             @Param("changeId") String changeId);

    @Select("""
            SELECT item_id       AS "itemId",
                   entity_type   AS "entityType",
                   entity_id     AS "entityId",
                   action        AS "action",
                   selected      AS "selected",
                   blocking_level AS "blockingLevel",
                   reason        AS "reason",
                   after_state::text AS "afterState"
            FROM orgauth_org.org_change_impact_item
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            ORDER BY item_id
            """)
    List<Map<String, Object>> selectImpactItems(@Param("tenantId") String tenantId,
                                                @Param("changeId") String changeId);
}
