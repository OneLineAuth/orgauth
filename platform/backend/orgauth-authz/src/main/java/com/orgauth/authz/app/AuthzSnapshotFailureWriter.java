package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzSnapshotMapper;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 消费失败标记：独立事务写 outbox 的 retry / DEAD。
 *
 * <p><b>为什么单独一个 Bean + REQUIRES_NEW</b>：主消费事务一旦遇到数据库异常就会
 * rollback-only，在同事务里再 UPDATE 只会一起回滚，表现为"事件永远 NEW、重试计数永远是 0"。
 * 独立事务提交重试标记，主事务回滚快照的半成品，下一轮再幂等重放。</p>
 */
@Service
public class AuthzSnapshotFailureWriter {

    private static final int RETRY_DELAY_SECONDS = 5;

    private final AuthzSnapshotMapper mapper;
    private final ClockProvider clock;

    public AuthzSnapshotFailureWriter(AuthzSnapshotMapper mapper, ClockProvider clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(String tenantId, String messageId, int retryCount, boolean dead) {
        if (dead) {
            mapper.markDead(tenantId, messageId, retryCount);
        } else {
            mapper.markRetry(tenantId, messageId, retryCount,
                    clock.now().plusSeconds(RETRY_DELAY_SECONDS));
        }
    }
}
