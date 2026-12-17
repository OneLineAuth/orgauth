package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;

/**
 * TD-007 快照消费：outbox → authz 快照的消费 SQL。
 *
 * <p>读 {@code orgauth_core.outbox_message} 属于共享平台表（ADR-006），
 * 不是对 assign/org 业务 schema 的耦合；事件 payload 里已经是快照行，
 * 消费端不再回查源域。</p>
 */
@Mapper
public interface AuthzSnapshotMapper {

    /** 扫描活跃租户；消费者按租户逐个处理（RLS 需要 app.current_tenant）。 */
    @Select("SELECT tenant_id FROM orgauth_core.tenant WHERE is_active ORDER BY tenant_id")
    List<String> selectActiveTenantIds();

    /**
     * 取本租户待处理事件。FOR UPDATE SKIP LOCKED 保证多实例不会重复消费同一条；
     * next_retry_at 控制失败退避，避免毒事件卡死整批。
     */
    @Select("""
            SELECT message_id  AS "messageId",
                   aggregate_id AS "aggregateId",
                   event_type  AS "eventType",
                   payload::text AS "payload",
                   created_at  AS "createdAt",
                   retry_count AS "retryCount"
            FROM orgauth_core.outbox_message
            WHERE tenant_id = #{tenantId}
              AND status = 'NEW'
              AND event_type IN ('ASSIGNMENT_SNAPSHOT', 'ORG_HIERARCHY_SNAPSHOT')
              AND (next_retry_at IS NULL OR next_retry_at <= now())
            ORDER BY created_at, message_id
            LIMIT #{limit}
            FOR UPDATE SKIP LOCKED
            """)
    List<OutboxRow> selectPending(@Param("tenantId") String tenantId,
                                  @Param("limit") int limit);

    /**
     * 任职快照 upsert。
     *
     * <p><b>{@code legal_entity_id}（V24）必须由消费端写入</b>：V24 只加列，注释写明
     * "由快照消费者写入"；漏掉这一列，线上该列恒 NULL，{@code subject_context.legal_entity_id}
     * 永远取不到（T2 不成立）。冲突更新同样刷新该列，保证"同一版本重放"不会留下旧值。</p>
     *
     * <p><b>不覆盖原则（返工 F4）</b>：冲突更新用
     * {@code COALESCE(现值, EXCLUDED)}——已有非空值不得被事件/回填的 NULL 或另一口径覆盖。
     * 内部全量回填与运维 SQL 回填共用这一口径，避免"SQL 回填出继承值后，再跑一次全量回填
     * 又被 assignment 的 NULL 覆盖回去"。</p>
     */
    /** 只增表：同 (tenant_id, assignment_id, version_no) 重复同步忽略；app 无 UPDATE（V36 自检）。 */
    @Insert("""
            INSERT INTO orgauth_authz.authz_assignment_snapshot
                (tenant_id, assignment_id, version_no, party_id, org_unit_id, legal_entity_id,
                 position_id,
                 is_primary, assignment_type, org_nature, record_status,
                 valid_from, valid_to, transaction_from, transaction_to,
                 source_message_id, synced_at)
            VALUES
                (#{tenantId}, #{assignmentId}, #{versionNo}, #{partyId}, #{orgUnitId}, #{legalEntityId},
                 #{positionId},
                 #{isPrimary}, #{assignmentType}, #{orgNature}, #{recordStatus},
                 #{validFrom}, #{validTo}, #{transactionFrom}, #{transactionTo},
                 #{sourceMessageId}, now())
            ON CONFLICT (tenant_id, assignment_id, version_no) DO NOTHING
            """)
    int upsertAssignment(@Param("tenantId") String tenantId,
                         @Param("assignmentId") String assignmentId,
                         @Param("versionNo") int versionNo,
                         @Param("partyId") String partyId,
                         @Param("orgUnitId") String orgUnitId,
                         @Param("legalEntityId") String legalEntityId,
                         @Param("positionId") String positionId,
                         @Param("isPrimary") boolean isPrimary,
                         @Param("assignmentType") String assignmentType,
                         @Param("orgNature") String orgNature,
                         @Param("recordStatus") String recordStatus,
                         @Param("validFrom") Instant validFrom,
                         @Param("validTo") Instant validTo,
                         @Param("transactionFrom") Instant transactionFrom,
                         @Param("transactionTo") Instant transactionTo,
                         @Param("sourceMessageId") String sourceMessageId);

    /**
     * 增量写入侧的法人继承（返工 F4 / 契约 v2.0 §2-P5）。
     *
     * <p>当事件里的 {@code assignment.legal_entity_id} 为空时，快照消费者必须回退取
     * 该 {@code org_unit} 的法人，并在写快照前物化。这里只取<b>当前认知行</b>：
     * {@code valid_to} 与 {@code transaction_to} 同时为 {@code infinity}，
     * 否则多版本组织行会把结果放大/取到历史版本。</p>
     *
     * <p><b>ADR-013 R9（已登记例外）</b>：authz → orgauth_org.org_unit 的只读，
     * 仅用于写入侧继承，读路径仍只读本 schema 快照（TD-007）。</p>
     */
    @Select("""
            SELECT o.legal_entity_id
              FROM orgauth_org.org_unit o -- ADR-013 R9（已登记：仅写入侧继承只读）
             WHERE o.tenant_id = #{tenantId}
               AND o.org_unit_id = #{orgUnitId}
               AND o.valid_to = 'infinity'::timestamptz
               AND o.transaction_to = 'infinity'::timestamptz
             LIMIT 1
            """)
    String selectCurrentOrgUnitLegalEntity(@Param("tenantId") String tenantId,
                                           @Param("orgUnitId") String orgUnitId);

    @Insert("""
            INSERT INTO orgauth_authz.authz_org_path_snapshot
                (tenant_id, hierarchy_id, version_no, view_id, parent_id, child_id,
                 path, depth, record_status,
                 valid_from, valid_to, transaction_from, transaction_to,
                 source_message_id, synced_at)
            VALUES
                (#{tenantId}, #{hierarchyId}, #{versionNo}, #{viewId}, #{parentId}, #{childId},
                 CAST(#{path} AS ltree), #{depth}, #{recordStatus},
                 #{validFrom}, #{validTo}, #{transactionFrom}, #{transactionTo},
                 #{sourceMessageId}, now())
            ON CONFLICT (tenant_id, hierarchy_id, version_no) DO UPDATE SET
                view_id = EXCLUDED.view_id,
                parent_id = EXCLUDED.parent_id,
                child_id = EXCLUDED.child_id,
                path = EXCLUDED.path,
                depth = EXCLUDED.depth,
                record_status = EXCLUDED.record_status,
                valid_from = EXCLUDED.valid_from,
                valid_to = EXCLUDED.valid_to,
                transaction_from = EXCLUDED.transaction_from,
                transaction_to = EXCLUDED.transaction_to,
                source_message_id = EXCLUDED.source_message_id,
                synced_at = now()
            """)
    int upsertOrgPath(@Param("tenantId") String tenantId,
                      @Param("hierarchyId") String hierarchyId,
                      @Param("versionNo") int versionNo,
                      @Param("viewId") String viewId,
                      @Param("parentId") String parentId,
                      @Param("childId") String childId,
                      @Param("path") String path,
                      @Param("depth") int depth,
                      @Param("recordStatus") String recordStatus,
                      @Param("validFrom") Instant validFrom,
                      @Param("validTo") Instant validTo,
                      @Param("transactionFrom") Instant transactionFrom,
                      @Param("transactionTo") Instant transactionTo,
                      @Param("sourceMessageId") String sourceMessageId);

    @Insert("""
            INSERT INTO orgauth_authz.authz_snapshot_watermark
                (tenant_id, stream, last_message_id, last_event_at, updated_at)
            VALUES (#{tenantId}, #{stream}, #{lastMessageId}, #{lastEventAt}, now())
            ON CONFLICT (tenant_id, stream) DO UPDATE SET
                last_message_id = EXCLUDED.last_message_id,
                last_event_at = EXCLUDED.last_event_at,
                updated_at = now()
            WHERE orgauth_authz.authz_snapshot_watermark.last_event_at <= EXCLUDED.last_event_at
            """)
    int upsertWatermark(@Param("tenantId") String tenantId,
                        @Param("stream") String stream,
                        @Param("lastMessageId") String lastMessageId,
                        @Param("lastEventAt") Instant lastEventAt);

    @Select("SELECT count(*) FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id = #{tenantId}")
    long countAssignmentSnapshot(@Param("tenantId") String tenantId);

    @Select("SELECT count(*) FROM orgauth_authz.authz_org_path_snapshot WHERE tenant_id = #{tenantId}")
    long countOrgPathSnapshot(@Param("tenantId") String tenantId);

    @Insert("""
            INSERT INTO orgauth_authz.authz_org_view_snapshot
                (tenant_id, view_id, view_code, view_name, is_active, source_message_id, synced_at)
            VALUES
                (#{tenantId}, #{viewId}, #{viewCode}, #{viewName}, #{isActive}, NULL, now())
            ON CONFLICT (tenant_id, view_id) DO UPDATE SET
                view_code = EXCLUDED.view_code,
                view_name = EXCLUDED.view_name,
                is_active = EXCLUDED.is_active,
                synced_at = now()
            """)
    int upsertView(@Param("tenantId") String tenantId,
                   @Param("viewId") String viewId,
                   @Param("viewCode") String viewCode,
                   @Param("viewName") String viewName,
                   @Param("isActive") boolean isActive);

    @Select("SELECT count(*) FROM orgauth_authz.authz_org_view_snapshot WHERE tenant_id = #{tenantId}")
    long countViewSnapshot(@Param("tenantId") String tenantId);

    @Update("""
            UPDATE orgauth_core.outbox_message
            SET status = 'ACKED', updated_by = 'SYSTEM_SNAPSHOT', updated_at = now()
            WHERE tenant_id = #{tenantId} AND message_id = #{messageId} AND status = 'NEW'
            """)
    int markAcked(@Param("tenantId") String tenantId, @Param("messageId") String messageId);

    @Update("""
            UPDATE orgauth_core.outbox_message
            SET retry_count = #{retryCount}, next_retry_at = #{nextRetryAt},
                updated_by = 'SYSTEM_SNAPSHOT', updated_at = now()
            WHERE tenant_id = #{tenantId} AND message_id = #{messageId} AND status = 'NEW'
            """)
    int markRetry(@Param("tenantId") String tenantId,
                  @Param("messageId") String messageId,
                  @Param("retryCount") int retryCount,
                  @Param("nextRetryAt") Instant nextRetryAt);

    @Update("""
            UPDATE orgauth_core.outbox_message
            SET status = 'DEAD', retry_count = #{retryCount},
                updated_by = 'SYSTEM_SNAPSHOT', updated_at = now()
            WHERE tenant_id = #{tenantId} AND message_id = #{messageId} AND status = 'NEW'
            """)
    int markDead(@Param("tenantId") String tenantId,
                 @Param("messageId") String messageId,
                 @Param("retryCount") int retryCount);

    /** MyBatis 结果行（别名与字段同名，避免 map-underscore-to-camel-case=false 时映射不到）。 */
    class OutboxRow {
        private String messageId;
        private String aggregateId;
        private String eventType;
        private String payload;
        private Instant createdAt;
        private int retryCount;

        public String getMessageId() { return messageId; }
        public void setMessageId(String messageId) { this.messageId = messageId; }
        public String getAggregateId() { return aggregateId; }
        public void setAggregateId(String aggregateId) { this.aggregateId = aggregateId; }
        public String getEventType() { return eventType; }
        public void setEventType(String eventType) { this.eventType = eventType; }
        public String getPayload() { return payload; }
        public void setPayload(String payload) { this.payload = payload; }
        public Instant getCreatedAt() { return createdAt; }
        public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
        public int getRetryCount() { return retryCount; }
        public void setRetryCount(int retryCount) { this.retryCount = retryCount; }
    }
}
