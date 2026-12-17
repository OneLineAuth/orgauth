package com.orgauth.org.domain.event;

/**
 * 领域事件发布端口（outbox 抽象）。
 *
 * <p>为什么接口放在 domain，而实现（写 outbox 表）放在 infra：
 * 应用服务需要"在同一事务里发事件"，但它不应该知道事件是写本地消息表、还是发 Kafka。
 * 接口在 domain = 业务语义；实现在 infra = 技术细节。将来换 MQ 只换实现。
 *
 * <p>为什么 publish 必须与业务写入在同一事务：
 * 若先提交业务再发消息，进程在两步之间崩溃会产生"数据变了、事件没发"的静默不一致；
 * 而 outbox 表与业务表在同一库，天然同事务。消费端按 message_id / entity_version 幂等。
 */
public interface DomainEventPublisher {

    /**
     * @param aggregateId   聚合根 ID（这里就是 orgUnitId，保证同一实体串行投递）
     * @param eventType     事件类型，如 ORG_UNIT_UPDATED
     * @param entityVersion 版本号，参与 outbox 幂等键（冻结包 U14）
     * @param payload       事件载荷（contract 里的 DTO record）
     */
    void publish(String aggregateId, String eventType, int entityVersion, Object payload);
}
