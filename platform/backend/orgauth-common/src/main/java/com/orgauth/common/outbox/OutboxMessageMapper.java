package com.orgauth.common.outbox;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;

/**
 * outbox_message 写入（TD-007：三个服务共用，避免每域复制一份）。
 *
 * <p>表在 {@code orgauth_core}（ADR-006）；本 Mapper 只负责 INSERT，
 * 读取/投递属于消费者，不放这里（防止业务域 infra 长成投递器）。</p>
 *
 * <p>幂等键（U14）：{@code UNIQUE(aggregate_id, event_type, payload->>'entity_version')}。
 * 因此 payload 必须带顶层 {@code entity_version}，由 {@link OutboxEventWriter} 统一补齐。</p>
 */
@Mapper
public interface OutboxMessageMapper {

    @Insert("""
            INSERT INTO orgauth_core.outbox_message
                (message_id, tenant_id, aggregate_id, event_type, payload, status, retry_count,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{messageId}, #{tenantId}, #{aggregateId}, #{eventType},
                 CAST(#{payload} AS jsonb), 'NEW', 0,
                 #{actorId}, #{createdAt}, #{actorId}, #{createdAt})
            """)
    int insert(@Param("messageId") String messageId,
               @Param("tenantId") String tenantId,
               @Param("aggregateId") String aggregateId,
               @Param("eventType") String eventType,
               @Param("payload") String payload,
               @Param("actorId") String actorId,
               @Param("createdAt") Instant createdAt);
}
