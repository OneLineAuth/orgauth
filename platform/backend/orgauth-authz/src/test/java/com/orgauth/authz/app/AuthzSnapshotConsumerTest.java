package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzSnapshotMapper;
import com.orgauth.authz.infra.AuthzSnapshotTenantLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ADR-018 §2：多节点下"抢不到租户锁 → 本轮跳过"，且不重试、不报错。
 */
@ExtendWith(MockitoExtension.class)
class AuthzSnapshotConsumerTest {

    @Mock
    private AuthzSnapshotMapper mapper;
    @Mock
    private AuthzSnapshotConsumerTx tx;
    @Mock
    private AuthzSnapshotTenantLock tenantLock;

    @Test
    @DisplayName("其他节点持有租户锁：本轮不消费，也不异常")
    void skipsTenantWhenLockHeldByAnotherNode() {
        when(mapper.selectActiveTenantIds()).thenReturn(List.of("T1"));
        when(tenantLock.tryRun(eq("T1"), any())).thenReturn(null);

        new AuthzSnapshotConsumer(mapper, tx, tenantLock).sweep();

        verifyNoInteractions(tx);
    }

    @Test
    @DisplayName("抢到锁：正常调用事务体消费")
    void consumesTenantWhenLockAcquired() {
        when(mapper.selectActiveTenantIds()).thenReturn(List.of("T1", "T2"));
        // 锁桩要真的执行任务体，否则只能证明"没跳过"，不能证明"消费了"
        when(tenantLock.tryRun(any(), any())).thenAnswer(invocation ->
                ((AuthzSnapshotTenantLock.TenantTask) invocation.getArgument(1)).run());

        new AuthzSnapshotConsumer(mapper, tx, tenantLock).sweep();

        verify(tx).consume("T1");
        verify(tx).consume("T2");
    }
}
