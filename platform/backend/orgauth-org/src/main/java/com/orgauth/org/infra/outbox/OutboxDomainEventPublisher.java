package com.orgauth.org.infra.outbox;

import com.orgauth.common.outbox.OutboxEventWriter;
import com.orgauth.org.domain.event.DomainEventPublisher;
import org.springframework.stereotype.Component;

/**
 * 领域事件发布器：委托 common 的 {@link OutboxEventWriter}。
 *
 * <p>TD-007 快照发布：outbox 写入从 org 私有的 {@code OutboxMapper} 收口到 common，
 * 让 assign/authz 也能复用同一套"同事务写 outbox + 自动补 entity_version"的实现。
 * 本类保留为 {@link DomainEventPublisher} 的适配层，避免 domain 依赖 common.outbox 具体类。</p>
 */
@Component
public class OutboxDomainEventPublisher implements DomainEventPublisher {

    private final OutboxEventWriter writer;

    public OutboxDomainEventPublisher(OutboxEventWriter writer) {
        this.writer = writer;
    }

    @Override
    public void publish(String aggregateId, String eventType, int entityVersion, Object payload) {
        writer.publish(aggregateId, eventType, entityVersion, payload);
    }
}
