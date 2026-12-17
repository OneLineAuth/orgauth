package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.DecisionLogEntry;
import com.orgauth.common.tenant.TenantContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-018 §3：队列满降级、flush 失败不丢、优雅停机全部落库。
 */
class DecisionLogWriterTest {

    private final AuthzDecisionLogMapper mapper = mock(AuthzDecisionLogMapper.class);
    private final DecisionLogBatchWriter batchWriter = mock(DecisionLogBatchWriter.class);
    private final DecisionLogSyncWriter syncWriter = mock(DecisionLogSyncWriter.class);

    @Test
    @DisplayName("队列满：降级为独立事务同步写，不丢")
    void fallsBackToSyncWriteWhenQueueFull() {
        DecisionLogWriter writer = writer(1, 100);
        DecisionLogEntry first = entry("L-1");
        DecisionLogEntry second = entry("L-2");

        writer.write(first);
        writer.write(second);

        assertThat(writer.getQueueSize()).isEqualTo(1);
        verify(syncWriter).write(second);
        assertThat(writer.getSyncFallbackCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("flush 失败：整批重新入队，恢复后下一次 flush 全部落库")
    void requeuesBatchWhenFlushFails() {
        DecisionLogWriter writer = writer(10, 100);
        writer.write(entry("L-1"));
        writer.write(entry("L-2"));
        when(batchWriter.write(anyList()))
                .thenThrow(new RuntimeException("db down"))
                .thenReturn(2);

        writer.flushAndWait();
        assertThat(writer.getQueueSize()).isEqualTo(2);

        writer.flushAndWait();
        assertThat(writer.getQueueSize()).isZero();
        verify(batchWriter, times(2)).write(anyList());
        assertThat(writer.getFlushedCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("优雅停机：flush 队列至空，调用 @PreDestroy 后无残留")
    void flushesEverythingOnShutdown() {
        DecisionLogWriter writer = writer(100, 100);
        AtomicInteger batchCalls = new AtomicInteger();
        when(batchWriter.write(anyList())).thenAnswer(invocation -> {
            batchCalls.incrementAndGet();
            return ((List<?>) invocation.getArgument(0)).size();
        });
        for (int i = 0; i < 7; i++) {
            writer.write(entry("L-" + i));
        }

        writer.shutdown();

        assertThat(writer.getQueueSize()).isZero();
        assertThat(batchCalls).hasValue(1);
        assertThat(writer.getFlushedCount()).isEqualTo(7);
        verify(syncWriter, never()).write(any());
    }

    @Test
    @DisplayName("flush 在 scheduler 线程按条目租户设置 TenantContext（RLS SET LOCAL 依赖它）")
    void flushSetsTenantContextPerEntry() {
        DecisionLogWriter writer = writer(10, 100);
        List<String> tenantsSeen = new ArrayList<>();
        when(batchWriter.write(anyList())).thenAnswer(invocation -> {
            tenantsSeen.add(TenantContext.peek());
            List<?> group = invocation.getArgument(0);
            return group.size();
        });
        DecisionLogEntry t1 = entry("L-T1");
        DecisionLogEntry t2 = entry("L-T2");
        t2.setTenantId("T2");
        writer.write(t1);
        writer.write(t2);

        writer.flushAndWait();

        assertThat(tenantsSeen).containsExactlyInAnyOrder("T1", "T2");
        assertThat(TenantContext.peek()).isNull();
    }

    private DecisionLogWriter writer(int capacity, int batchSize) {
        return new DecisionLogWriter(mapper, batchWriter, syncWriter,
                true, capacity, batchSize, 1_000L);
    }

    private static DecisionLogEntry entry(String logId) {
        DecisionLogEntry entry = new DecisionLogEntry();
        entry.setLogId(logId);
        entry.setTenantId("T1");
        entry.setPartyId("P1");
        entry.setPayload("{}");
        entry.setDecision("ALLOW");
        entry.setNow(Instant.parse("2026-11-17T00:00:00Z"));
        entry.setAsOf(entry.getNow());
        entry.setAsKnownAt(entry.getNow());
        return entry;
    }
}
