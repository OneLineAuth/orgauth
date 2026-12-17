package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzSnapshotMapper;
import com.orgauth.authz.infra.AuthzSnapshotTenantLock;
import com.orgauth.common.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 快照消费者调度器：只负责"遍历租户 + 逐租户调事务体"。
 *
 * <p>RLS 切面在进入 {@code @Transactional} 方法体之前读取 TenantContext，
 * 所以必须在调用前 set；事务体内部不设置。</p>
 *
 * <p><b>多节点（ADR-018）</b>：每个租户的整轮消费由 PostgreSQL 会话 advisory lock
 * 保护，抢不到锁说明别的节点正在消费该租户，本轮直接跳过（不报错、不重试、不等待）。
 * outbox 的 {@code FOR UPDATE SKIP LOCKED} 保留为第二道防线。</p>
 *
 * <p>可通过 {@code orgauth.authz.snapshot.consumer-enabled=false}
 * （或环境变量 ORGAUTH_AUTHZ_SNAPSHOT_CONSUMER=false）关闭。</p>
 */
@Component
@ConditionalOnProperty(name = "orgauth.authz.snapshot.consumer-enabled",
        havingValue = "true", matchIfMissing = true)
public class AuthzSnapshotConsumer {

    private static final Logger log = LoggerFactory.getLogger(AuthzSnapshotConsumer.class);

    private final AuthzSnapshotMapper mapper;
    private final AuthzSnapshotConsumerTx tx;
    private final AuthzSnapshotTenantLock tenantLock;

    public AuthzSnapshotConsumer(AuthzSnapshotMapper mapper, AuthzSnapshotConsumerTx tx,
                                 AuthzSnapshotTenantLock tenantLock) {
        this.mapper = mapper;
        this.tx = tx;
        this.tenantLock = tenantLock;
    }

    /** 启动即补一轮：服务重启期间积累的事件要尽快消费。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        sweep();
    }

    @Scheduled(fixedDelay = 1_000L, initialDelay = 1_000L)
    public void sweep() {
        List<String> tenantIds;
        try {
            tenantIds = mapper.selectActiveTenantIds();
        } catch (Exception e) {
            log.warn("快照消费：读取租户列表失败，本轮跳过：{}", e.toString());
            return;
        }

        int total = 0;
        int skipped = 0;
        for (String tenantId : tenantIds) {
            TenantContext.set(tenantId);
            try {
                Integer applied = tenantLock.tryRun(tenantId, () -> tx.consume(tenantId));
                if (applied == null) {
                    // 另一个节点正在消费该租户：本轮跳过，下一轮自然重来。
                    skipped++;
                } else {
                    total += applied;
                }
            } catch (Exception e) {
                log.error("快照消费租户 {} 失败：{}", tenantId, e.toString());
            } finally {
                TenantContext.clear();
            }
        }
        if (total > 0) {
            log.info("快照消费：本轮写入 {} 个事件", total);
        }
        if (skipped > 0) {
            log.debug("快照消费：{} 个租户由其他节点持有，本轮跳过", skipped);
        }
    }
}
