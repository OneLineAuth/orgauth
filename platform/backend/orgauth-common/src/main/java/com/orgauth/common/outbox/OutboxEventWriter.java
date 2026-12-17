package com.orgauth.common.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;

/**
 * 事务性 outbox 写入器（TD-007 / ADR-006）。
 *
 * <p><b>必须与业务写在同一个事务</b>：本类不标注 {@code @Transactional}，
 * 由 app 层的 {@code @Transactional} 方法调用，借同一连接写入 outbox；
 * 业务回滚时事件一起回滚，不会出现"数据变了、事件没发"。</p>
 *
 * <p><b>entity_version 统一补齐</b>：冻结包 U14 的唯一索引依赖
 * {@code payload->>'entity_version'}。不同服务的 ObjectMapper 命名策略可能不同，
 * 这里在序列化后显式补一个顶层字段，避免"某个服务漏写 → 幂等索引不生效"。</p>
 */
public class OutboxEventWriter {

    private static final String STATUS_NEW = "NEW";
    private static final String ENTITY_VERSION = "entity_version";

    private final OutboxMessageMapper mapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;

    public OutboxEventWriter(OutboxMessageMapper mapper, IdGenerator idGenerator,
                             ClockProvider clock, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    public void publish(String aggregateId, String eventType, int entityVersion, Object payload) {
        final String json;
        try {
            JsonNode node = objectMapper.valueToTree(payload);
            if (!(node instanceof ObjectNode object)) {
                throw new IllegalStateException("outbox payload 必须是 JSON 对象：" + eventType);
            }
            object.put(ENTITY_VERSION, entityVersion);
            json = objectMapper.writeValueAsString(object);
        } catch (Exception e) {
            // 序列化失败是编码错误，必须让业务事务回滚，不能写一条坏事件
            throw new IllegalStateException("outbox 事件序列化失败：" + eventType, e);
        }

        mapper.insert(idGenerator.nextId(), TenantContext.require(), aggregateId, eventType,
                json, ActorContext.current(), clock.now());
    }
}
