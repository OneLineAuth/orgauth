package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 变更工单的读写（{@code org_change_event}，非时态表，状态机推进）。
 */
@Mapper
public interface ChangeEventMapper {

    /**
     * 该部门是否已有未完成变更（X03 部分唯一索引 idx_org_change_active 的应用层前置检查）。
     *
     * <p>数据库索引是最后一道防线；这里先查一次，是为了给用户一个能看懂的单号，
     * 而不是让他看到一条 unique violation。</p>
     */
    @Select("""
            SELECT change_id FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId}
              AND target_org_unit_id = #{orgUnitId}
              AND status IN ('PENDING','EXECUTING','FAILED')
            LIMIT 1
            """)
    String selectActiveChangeId(@Param("tenantId") String tenantId,
                                @Param("orgUnitId") String orgUnitId);

    @Insert("""
            INSERT INTO orgauth_org.org_change_event
                (change_id, tenant_id, change_no, change_type, target_scope, target_org_unit_id,
                 status, effect_date, operator_id, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{changeId}, #{tenantId}, #{changeNo}, #{changeType}, #{targetScope}, #{targetOrgUnitId},
                 'PENDING', #{effectDate}, #{operatorId}, #{operatorId}, #{now}, #{operatorId}, #{now})
            """)
    int insertPendingChange(@Param("changeId") String changeId,
                            @Param("tenantId") String tenantId,
                            @Param("changeNo") String changeNo,
                            @Param("changeType") String changeType,
                            @Param("targetScope") String targetScope,
                            @Param("targetOrgUnitId") String targetOrgUnitId,
                            @Param("effectDate") LocalDate effectDate,
                            @Param("operatorId") String operatorId,
                            @Param("now") Instant now);

    @Select("""
            SELECT status AS "status" FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            """)
    String selectStatus(@Param("tenantId") String tenantId, @Param("changeId") String changeId);

    @Select("""
            SELECT status              AS "status",
                   change_type         AS "changeType",
                   target_org_unit_id  AS "targetOrgUnitId",
                   effect_date         AS "effectDate",
                   created_by          AS "operator"
            FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            """)
    java.util.Map<String, Object> selectChange(@Param("tenantId") String tenantId,
                                               @Param("changeId") String changeId);

    /** PENDING → EXECUTING。带 status 条件做乐观并发：两个执行请求只有一个能推进。 */
    @Update("""
            UPDATE orgauth_org.org_change_event
               SET status = 'EXECUTING', executed_by = #{actorId},
                   updated_by = #{actorId}, updated_at = #{now}
             WHERE tenant_id = #{tenantId} AND change_id = #{changeId} AND status = 'PENDING'
            """)
    int markExecuting(@Param("tenantId") String tenantId,
                      @Param("changeId") String changeId,
                      @Param("actorId") String actorId,
                      @Param("now") Instant now);

    /** EXECUTING → EFFECTIVE。 */
    @Update("""
            UPDATE orgauth_org.org_change_event
               SET status = 'EFFECTIVE',
                   executed_at = #{now}, executed_by = #{actorId},
                   approved_by = #{actorId}, approved_at = #{now},
                   updated_by = #{actorId}, updated_at = #{now}
             WHERE tenant_id = #{tenantId} AND change_id = #{changeId} AND status = 'EXECUTING'
            """)
    int markEffective(@Param("tenantId") String tenantId,
                      @Param("changeId") String changeId,
                      @Param("actorId") String actorId,
                      @Param("now") Instant now);

    /** 回滚工单：因为是**新工单**（不能改原工单状态），必须带 parent_change_id。 */
    @Insert("""
            INSERT INTO orgauth_org.org_change_event
                (change_id, tenant_id, change_no, change_type, target_scope, target_org_unit_id, status,
                 effect_date, operator_id, parent_change_id,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{changeId}, #{tenantId}, #{changeNo}, 'ROLLBACK', 'ORG', #{targetOrgUnitId}, 'PENDING',
                 #{effectDate}, #{operatorId}, #{parentChangeId},
                 #{operatorId}, #{now}, #{operatorId}, #{now})
            """)
    int insertRollbackChange(@Param("changeId") String changeId,
                             @Param("tenantId") String tenantId,
                             @Param("changeNo") String changeNo,
                             @Param("targetOrgUnitId") String targetOrgUnitId,
                             @Param("effectDate") LocalDate effectDate,
                             @Param("parentChangeId") String parentChangeId,
                             @Param("operatorId") String operatorId,
                             @Param("now") Instant now);

    /** 映射的"反向"版本：把原始 mapping 的 source/target 对调后挂到回滚工单上。 */
    @Select("""
            SELECT change_type AS "changeType", status AS "status"
            FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            """)
    java.util.Map<String, Object> selectChangeHeader(@Param("tenantId") String tenantId,
                                                     @Param("changeId") String changeId);

    /**
     * 记录"源→目标"映射（合并/拆分/搬迁回滚的依据）。
     *
     * <p>必须在<b>提交时</b>落，不能等执行时再算：从提交到执行可能隔几天，
     * 期间组织结构会变，那时再推断"当初要合并谁"就可能推错。</p>
     */
    @Insert("""
            INSERT INTO orgauth_org.org_change_mapping
                (mapping_id, tenant_id, change_id, entity_type, source_id, target_id,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{mappingId}, #{tenantId}, #{changeId}, #{entityType}, #{sourceId}, #{targetId},
                 #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertMapping(@Param("mappingId") String mappingId,
                      @Param("tenantId") String tenantId,
                      @Param("changeId") String changeId,
                      @Param("entityType") String entityType,
                      @Param("sourceId") String sourceId,
                      @Param("targetId") String targetId,
                      @Param("actorId") String actorId,
                      @Param("now") Instant now);

    /** 物化重试时写映射：唯一约束兜底，已存在就跳过（不抛异常）。 */
    @Insert("""
            INSERT INTO orgauth_org.org_change_mapping
                (mapping_id, tenant_id, change_id, entity_type, source_id, target_id,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{mappingId}, #{tenantId}, #{changeId}, #{entityType}, #{sourceId}, #{targetId},
                 #{actorId}, #{now}, #{actorId}, #{now})
            ON CONFLICT (change_id, entity_type, source_id, target_id) DO NOTHING
            """)
    int insertMappingIfAbsent(@Param("mappingId") String mappingId,
                              @Param("tenantId") String tenantId,
                              @Param("changeId") String changeId,
                              @Param("entityType") String entityType,
                              @Param("sourceId") String sourceId,
                              @Param("targetId") String targetId,
                              @Param("actorId") String actorId,
                              @Param("now") Instant now);

    @Select("""
            SELECT entity_type AS "entityType",
                   source_id   AS "sourceId",
                   target_id   AS "targetId"
            FROM orgauth_org.org_change_mapping
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId} AND entity_type = 'ORG'
            ORDER BY source_id
            """)
    java.util.List<java.util.Map<String, Object>> selectOrgMappings(@Param("tenantId") String tenantId,
                                                                   @Param("changeId") String changeId);

    /** 搬迁/层级调整：取某节点的"新父部门"（source=节点, target=新父）。 */
    @Select("""
            SELECT target_id FROM orgauth_org.org_change_mapping
            WHERE tenant_id = #{tenantId}
              AND change_id = #{changeId}
              AND entity_type = 'ORG'
              AND source_id = #{sourceId}
            LIMIT 1
            """)
    String selectOrgMappingTarget(@Param("tenantId") String tenantId,
                                  @Param("changeId") String changeId,
                                  @Param("sourceId") String sourceId);

    /** 已定但未物化的到期工单（物化驱动器的输入）。 */
    @Select("""
            SELECT change_id          AS "changeId",
                   change_type        AS "changeType",
                   target_org_unit_id AS "targetOrgUnitId",
                   effect_date::text  AS "effectDate"
            FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId}
              AND status = 'EFFECTIVE'
              AND materialized_at IS NULL
              AND effect_date <= CURRENT_DATE
            ORDER BY effect_date, change_id
            """)
    java.util.List<java.util.Map<String, Object>> selectDueChanges(@Param("tenantId") String tenantId);

    /** 单张到期且未物化的工单（物化事务内二次确认，避免拿调度列表的旧快照）。 */
    @Select("""
            SELECT change_id          AS "changeId",
                   change_type        AS "changeType",
                   target_org_unit_id AS "targetOrgUnitId",
                   effect_date::text  AS "effectDate"
            FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId}
              AND change_id = #{changeId}
              AND status = 'EFFECTIVE'
              AND materialized_at IS NULL
              AND effect_date <= CURRENT_DATE
            """)
    java.util.Map<String, Object> selectDueChange(@Param("tenantId") String tenantId,
                                                  @Param("changeId") String changeId);

    /**
     * 认领物化租约：只有一个实例能成功（10 分钟租约，过期可被其他实例重新认领）。
     *
     * @return 1 = 本实例拿到处理权；0 = 别人在物化或已物化
     */
    @Update("""
            UPDATE orgauth_org.org_change_event
               SET materializing_at = #{now},
                   updated_by = 'SYSTEM_MATERIALIZER',
                   updated_at = #{now}
             WHERE tenant_id = #{tenantId}
               AND change_id = #{changeId}
               AND status = 'EFFECTIVE'
               AND materialized_at IS NULL
               AND (materializing_at IS NULL
                    OR materializing_at < now() - interval '10 minutes')
            """)
    int claimMaterializing(@Param("tenantId") String tenantId,
                           @Param("changeId") String changeId,
                           @Param("now") Instant now);

    /** 释放物化租约（失败重试用）；不动 materialized_at。 */
    @Update("""
            UPDATE orgauth_org.org_change_event
               SET materializing_at = NULL,
                   updated_by = 'SYSTEM_MATERIALIZER',
                   updated_at = #{now}
             WHERE tenant_id = #{tenantId}
               AND change_id = #{changeId}
            """)
    int clearMaterializing(@Param("tenantId") String tenantId,
                           @Param("changeId") String changeId,
                           @Param("now") Instant now);

    /** 标记已物化（幂等：只有未物化的才会被更新）。 */
    @Update("""
            UPDATE orgauth_org.org_change_event
               SET materialized_at = #{now}, updated_by = #{actorId}, updated_at = #{now}
             WHERE tenant_id = #{tenantId} AND change_id = #{changeId} AND materialized_at IS NULL
            """)
    int markMaterialized(@Param("tenantId") String tenantId,
                         @Param("changeId") String changeId,
                         @Param("actorId") String actorId,
                         @Param("now") Instant now);

    /** 人员分流方案落库（SPLIT 执行时的唯一依据，见 SPLIT 执行设计 §2）。 */
    @Insert("""
            INSERT INTO orgauth_org.org_change_impact_item
                (item_id, tenant_id, change_id, entity_type, entity_id, action,
                 selected, blocking_level, reason, after_state,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{itemId}, #{tenantId}, #{changeId}, 'ASSIGNMENT', #{entityId}, #{action},
                 TRUE, 'INFO', #{reason}, #{afterState}::jsonb,
                 #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertImpactItem(@Param("itemId") String itemId,
                         @Param("tenantId") String tenantId,
                         @Param("changeId") String changeId,
                         @Param("entityId") String entityId,
                         @Param("action") String action,
                         @Param("reason") String reason,
                         @Param("afterState") String afterStateJson,
                         @Param("actorId") String actorId,
                         @Param("now") Instant now);

    @Select("""
            SELECT entity_id AS "entityId",
                   action    AS "action",
                   after_state ->> 'target_org_unit_id' AS "targetOrgUnitId"
            FROM orgauth_org.org_change_impact_item
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId} AND entity_type = 'ASSIGNMENT'
            ORDER BY item_id
            """)
    java.util.List<java.util.Map<String, Object>> selectMemberPlan(@Param("tenantId") String tenantId,
                                                                  @Param("changeId") String changeId);

    /** 回滚工单指向的原工单 ID（用于判断"回滚的是哪种变更"）。 */
    @Select("""
            SELECT parent_change_id FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            """)
    String selectParentChangeId(@Param("tenantId") String tenantId,
                                @Param("changeId") String changeId);

    /** 某张工单的变更类型（回滚执行时据此选择反向动作）。 */
    @Select("""
            SELECT change_type FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            """)
    String selectChangeType(@Param("tenantId") String tenantId,
                            @Param("changeId") String changeId);

    /** 物化时间；为空表示"已定但还没落库"。回滚前置校验用。 */
    @Select("""
            SELECT materialized_at FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            """)
    Instant selectMaterializedAt(@Param("tenantId") String tenantId,
                                 @Param("changeId") String changeId);

    /** 冲突提示要回带单号（用户认单号不认 UUID）。 */
    @Select("""
            SELECT change_no FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
            """)
    String selectChangeNo(@Param("tenantId") String tenantId, @Param("changeId") String changeId);

    /** 变更列表（G-18）：带目标部门名与操作人姓名，避免前端 N+1 查询。 */
    @Select("""
            <script>
            SELECT e.change_id          AS "changeId",
                   e.change_no          AS "changeNo",
                   e.change_type        AS "changeType",
                   e.target_org_unit_id AS "targetOrgUnitId",
                   o.org_name           AS "targetOrgName",
                   e.status             AS "status",
                   e.effect_date::text  AS "effectDate",
                   e.operator_id        AS "operatorId",
                   COALESCE(p.name, e.operator_id) AS "operatorName",
                   e.created_at         AS "createdAt",
                   e.executed_at        AS "executedAt",
                   e.materialized_at    AS "materializedAt",
                   e.parent_change_id   AS "parentChangeId"
            FROM orgauth_org.org_change_event e
            LEFT JOIN orgauth_org.org_unit o
              ON o.tenant_id = e.tenant_id AND o.org_unit_id = e.target_org_unit_id
             AND o.transaction_to = 'infinity'::timestamptz
            LEFT JOIN orgauth_core.party p
              ON p.tenant_id = e.tenant_id AND p.party_id = e.operator_id
            WHERE e.tenant_id = #{tenantId}
            <if test="status != null and status != ''">
                AND e.status = #{status}
            </if>
            ORDER BY e.created_at DESC, e.change_id DESC
            OFFSET #{offset} LIMIT #{limit}
            </script>
            """)
    java.util.List<java.util.Map<String, Object>> selectChangePage(@Param("tenantId") String tenantId,
                                                                  @Param("status") String status,
                                                                  @Param("offset") int offset,
                                                                  @Param("limit") int limit);

    @Select("""
            <script>
            SELECT count(*) FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId}
            <if test="status != null and status != ''">
                AND status = #{status}
            </if>
            </script>
            """)
    int countChanges(@Param("tenantId") String tenantId, @Param("status") String status);

    /** 多租户扫描用：驱动器必须逐租户设置上下文，否则 RLS 会过滤掉所有行。 */
    @Select("SELECT tenant_id FROM orgauth_core.tenant WHERE is_active ORDER BY tenant_id")
    java.util.List<String> selectActiveTenantIds();

    /** 24h 未物化告警：已生效、未物化、超过 hours 小时仍未落库的工单。 */
    @Select("""
            SELECT e.change_id          AS "changeId",
                   e.change_no          AS "changeNo",
                   e.change_type        AS "changeType",
                   e.target_org_unit_id AS "targetOrgUnitId",
                   o.org_name           AS "targetOrgName",
                   e.effect_date::text  AS "effectDate",
                   e.executed_at        AS "executedAt",
                   e.materializing_at   AS "materializingAt",
                   floor(extract(epoch from (now() - e.effect_date::timestamptz)) / 3600)::int
                                        AS "hoursOverdue"
            FROM orgauth_org.org_change_event e
            LEFT JOIN orgauth_org.org_unit o
              ON o.tenant_id = e.tenant_id AND o.org_unit_id = e.target_org_unit_id
             AND o.transaction_to = 'infinity'::timestamptz
            WHERE e.tenant_id = #{tenantId}
              AND e.status = 'EFFECTIVE'
              AND e.materialized_at IS NULL
              AND e.effect_date::timestamptz <= now() - make_interval(hours => #{hours})
            ORDER BY e.effect_date, e.change_id
            """)
    java.util.List<java.util.Map<String, Object>> selectStaleChanges(
            @Param("tenantId") String tenantId, @Param("hours") int hours);
}
