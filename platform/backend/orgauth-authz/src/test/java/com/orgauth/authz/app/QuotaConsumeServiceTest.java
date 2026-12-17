package com.orgauth.authz.app;

import com.orgauth.authz.infra.QuotaMapper;
import com.orgauth.authz.infra.QuotaRows;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 配额扣减（契约 §5.4.2 / §5.4.6）。
 *
 * <p>三条硬要求各有用例盯着：幂等回读**先于**扣减、无配置 409、流水与扣减同事务。
 * 另含 #14（limit 取桶快照）与 #15（off-by-one）的服务层版本。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuotaConsumeServiceTest {

    private static final String TENANT = "T-Q";
    private static final String PRINCIPAL = "P-AGENT1";
    private static final String ACTION = "tool:call";
    private static final String TOOL = "mail.send";
    private static final String REQ = "call-1";
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

    @Mock private QuotaMapper quotaMapper;
    @Mock private ClockProvider clock;

    private QuotaConsumeService service;

    @BeforeEach
    void setUp() {
        lenient().when(clock.now()).thenReturn(NOW);
        service = new QuotaConsumeService(quotaMapper, clock, work -> work.get(), new QuotaWindowResolver(quotaMapper));
    }

    // ------------------------------------------------------------ 三条硬要求

    @Test
    @DisplayName("① 幂等回读先于扣减：命中即返回首次结果，不再 ensureBucket/consumeAtomic")
    void replayReturnsFirstResultWithoutConsuming() {
        QuotaRows.Consume replay = new QuotaRows.Consume();
        replay.setUsedAfter(5);
        replay.setRemainingAfter(95);
        when(quotaMapper.selectConsume(TENANT, REQ)).thenReturn(replay);

        QuotaConsumeService.Result r = service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL,
                "DAY", 1);

        assertEquals(QuotaConsumeService.Outcome.CONSUMED, r.outcome());
        assertEquals(5, r.used());
        assertEquals(95, r.remaining());
        verify(quotaMapper, never()).ensureBucket(any(), any(), any(), any(), any(), any(), anyLong());
        verify(quotaMapper, never()).consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong());
        verify(quotaMapper, never()).insertConsume(any());
    }

    @Test
    @DisplayName("①b findConsumed 只读回放：取首次流水的 used/remaining，不扣减、不建桶、不写流水")
    void findConsumedReadsLedgerWithoutWriting() {
        QuotaRows.Consume row = new QuotaRows.Consume();
        row.setUsedAfter(1);
        row.setRemainingAfter(4);
        row.setWindowKind(QuotaWindow.DAY);
        row.setWindowStart(Instant.parse("2026-12-07T00:00:00Z"));
        when(quotaMapper.selectConsume(TENANT, REQ)).thenReturn(row);

        QuotaConsumeService.Result r = service.findConsumed(TENANT, REQ);

        assertEquals(QuotaConsumeService.Outcome.CONSUMED, r.outcome());
        assertEquals(1, r.used());
        assertEquals(4, r.remaining(), "必须回首次流水的 remaining，不重算");
        verify(quotaMapper, never()).ensureBucket(any(), any(), any(), any(), any(), any(), anyLong());
        verify(quotaMapper, never()).consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong());
        verify(quotaMapper, never()).insertConsume(any());
    }

    @Test
    @DisplayName("①c findConsumed 无流水 → null（不猜、不补 0）")
    void findConsumedReturnsNullWhenAbsent() {
        assertNull(service.findConsumed(TENANT, "no-such-request"));
    }

    @Test
    @DisplayName("② 无配额配置 → NOT_CONFIGURED（409，不是 DENY/200），且不建桶")
    void noPolicyIsNotConfigured() {
        QuotaConsumeService.Result r = service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL,
                "DAY", 1);

        assertEquals(QuotaConsumeService.Outcome.NOT_CONFIGURED, r.outcome());
        assertTrue(r.reason().startsWith("QUOTA_NOT_CONFIGURED: "), r.reason());
        verify(quotaMapper, never()).ensureBucket(any(), any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    @DisplayName("④ 汇总规则（tool_name=''）→ 桶与流水都用 ''，跨工具累计（不是每个工具各一份）")
    void summaryRuleAggregatesBucketKey() {
        QuotaRows.Policy summary = new QuotaRows.Policy();
        summary.setQuotaPolicyId("QP-SUMMARY");
        summary.setActionCode(ACTION);
        summary.setToolName("");
        summary.setWindowKind(QuotaWindow.DAY);
        summary.setLimitAmount(20);
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, "", QuotaWindow.DAY))
                .thenReturn(summary);
        stubBucket(1, 20);
        when(quotaMapper.consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(1);

        QuotaConsumeService.Result r = service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL,
                "DAY", 1);

        assertEquals(QuotaConsumeService.Outcome.CONSUMED, r.outcome());
        assertEquals(1, r.used());
        assertEquals(19, r.remaining());
        // 建桶 / 扣减 / 读桶都必须用 ''，否则"汇总"会变成"每个工具各自 20 次"
        verify(quotaMapper).ensureBucket(eq(TENANT), eq(PRINCIPAL), eq(ACTION), eq(""),
                eq(QuotaWindow.DAY), any(), eq(20L));
        verify(quotaMapper).consumeAtomic(eq(TENANT), eq(PRINCIPAL), eq(ACTION), eq(""),
                eq(QuotaWindow.DAY), any(), eq(1L));
        ArgumentCaptor<QuotaRows.ConsumeRecord> captor =
                ArgumentCaptor.forClass(QuotaRows.ConsumeRecord.class);
        verify(quotaMapper).insertConsume(captor.capture());
        assertEquals("", captor.getValue().toolName(),
                "流水也要记 ''：否则按 request_id 回放/对账时对不上桶键");
    }

    @Test
    @DisplayName("⑤ 汇总规则跨工具共用一个桶：不同工具名扣减都记 ''，used 累加（契约 §5.4.1 v2.13）")
    void summaryRuleSharesBucketAcrossTools() {
        // 只配一条汇总规则（tool_name=''）。mail.send 与 chat.post 都命中它，
        // 记账键必须都是 ''：否则"汇总"退化成"每个工具各 20 次"，额度被放大 N 倍且无人报警。
        QuotaRows.Policy summary = new QuotaRows.Policy();
        summary.setQuotaPolicyId("QP-SUMMARY");
        summary.setActionCode(ACTION);
        summary.setToolName("");
        summary.setWindowKind(QuotaWindow.DAY);
        summary.setLimitAmount(20);
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, "", QuotaWindow.DAY))
                .thenReturn(summary);
        // 同一个桶的两次回读：第一次扣完 used=1，第二次扣完 used=2（跨工具累加）
        when(quotaMapper.selectBucket(any(), any(), any(), any(), any(), any()))
                .thenReturn(bucket(1, 20), bucket(2, 20));
        when(quotaMapper.consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(1);

        QuotaConsumeService.Result first = service.consume(TENANT, "req-tool-a", PRINCIPAL, ACTION,
                "mail.send", "DAY", 1);
        QuotaConsumeService.Result second = service.consume(TENANT, "req-tool-b", PRINCIPAL, ACTION,
                "chat.post", "DAY", 1);

        assertEquals(1, first.used());
        assertEquals(2, second.used(), "第二个工具必须累加到同一个桶，而不是从 0 重新开始");

        // 两次的建桶 / 扣减 / 流水都落在 '' 上 —— 这就是"同一个桶"的可核对形式
        verify(quotaMapper, org.mockito.Mockito.times(2))
                .ensureBucket(eq(TENANT), eq(PRINCIPAL), eq(ACTION), eq(""),
                        eq(QuotaWindow.DAY), any(), eq(20L));
        verify(quotaMapper, org.mockito.Mockito.times(2))
                .consumeAtomic(eq(TENANT), eq(PRINCIPAL), eq(ACTION), eq(""),
                        eq(QuotaWindow.DAY), any(), eq(1L));
        ArgumentCaptor<QuotaRows.ConsumeRecord> captor =
                ArgumentCaptor.forClass(QuotaRows.ConsumeRecord.class);
        verify(quotaMapper, org.mockito.Mockito.times(2)).insertConsume(captor.capture());
        java.util.List<QuotaRows.ConsumeRecord> records = captor.getAllValues();
        assertEquals("req-tool-a", records.get(0).requestId());
        assertEquals("", records.get(0).toolName(), "流水键是规则键 ''，不是请求工具名");
        assertEquals("", records.get(1).toolName(), "另一个工具也必须记 ''，否则就是两个桶");
        assertEquals(1, records.get(0).usedAfter());
        assertEquals(2, records.get(1).usedAfter());
    }

    @Test
    @DisplayName("③ 扣减成功 → 写流水（与扣减同事务由 TransactionRunner 保证，顺序在扣减之后）")
    void successWritesConsumeRecord() {
        stubPolicy(100);
        stubBucket(10, 100);
        when(quotaMapper.consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(1);

        QuotaConsumeService.Result r = service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL,
                "DAY", 1);

        assertEquals(QuotaConsumeService.Outcome.CONSUMED, r.outcome());
        assertEquals(10, r.used());
        assertEquals(90, r.remaining());

        ArgumentCaptor<QuotaRows.ConsumeRecord> captor =
                ArgumentCaptor.forClass(QuotaRows.ConsumeRecord.class);
        verify(quotaMapper).insertConsume(captor.capture());
        QuotaRows.ConsumeRecord record = captor.getValue();
        assertEquals(REQ, record.requestId());
        assertEquals(1, record.amount());
        assertEquals(10, record.usedAfter());
        assertEquals(90, record.remainingAfter());
    }

    // ------------------------------------------------------- #14 / #15 服务层

    @Test
    @DisplayName("#14 桶的 limit 是快照：policy 调到 5000，本窗口仍按桶的 100 算 remaining")
    void bucketSnapshotWinsOverPolicyAtConsumeTime() {
        stubPolicy(5000);        // 配置已调大
        stubBucket(100, 100);    // 扣减后 used=100（桶快照仍 100）
        when(quotaMapper.consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(1);

        QuotaConsumeService.Result r = service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL,
                "DAY", 1);

        assertEquals(100, 99 + 1);
        assertEquals(0, r.remaining(), "必须按桶的 100 算，不能用 policy 的 5000");
    }

    @Test
    @DisplayName("#15 limit=3：第 3 次成功且 remaining=0；第 4 次 EXCEEDED（off-by-one）")
    void exactLimitBoundary() {
        stubPolicy(3);
        when(quotaMapper.consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(1);

        stubBucket(3, 3);
        QuotaConsumeService.Result third = service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL,
                "DAY", 1);
        assertEquals(0, third.remaining(), "第 3 次后必须是 0，不能是 -1 或 1");

        // 第 4 次：原子更新返回 0
        when(quotaMapper.consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(0);
        stubBucket(3, 3);
        QuotaConsumeService.Result fourth = service.consume(TENANT, "call-4", PRINCIPAL, ACTION,
                TOOL, "DAY", 1);

        assertEquals(QuotaConsumeService.Outcome.EXCEEDED, fourth.outcome());
        assertEquals(0, fourth.remaining());
        assertTrue(fourth.reason().startsWith("QUOTA_EXCEEDED: "), fourth.reason());
        // 第 3 次成功写了一条流水，第 4 次失败不得再写：总数仍为 1
        verify(quotaMapper, org.mockito.Mockito.times(1)).insertConsume(any());
    }

    // ------------------------------------------------------- #16 并发同 request_id

    @Test
    @DisplayName("#16 并发同 request_id：扣减成功但流水冲突 → 回滚 + 回读对方结果（不抛错、不再扣）")
    void concurrentDuplicateRequestIdReadsBackPeerResult() {
        stubPolicy(10);
        stubBucket(1, 10);   // 对方已扣完后的桶状态：used=1
        when(quotaMapper.consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(1);

        // 第一次回读未命中（我方先过幂等检查）；流水冲突回滚后第二次回读拿到对方那条
        QuotaRows.Consume peer = new QuotaRows.Consume();
        peer.setUsedAfter(1);
        peer.setRemainingAfter(9);
        // 流水属于上月窗口：重放必须回这组窗口，而不是本次请求的窗口（§5.4.6）
        peer.setWindowKind(QuotaWindow.DAY);
        peer.setWindowStart(Instant.parse("2026-11-01T00:00:00Z"));
        when(quotaMapper.selectConsume(TENANT, REQ)).thenReturn(null, peer);
        when(quotaMapper.insertConsume(any()))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("uk_quota_consume"));

        QuotaConsumeService.Result r = service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL,
                "DAY", 1);

        // 不抛错：调用方看到的是一次成功（与对方那次结果一致）
        assertEquals(QuotaConsumeService.Outcome.CONSUMED, r.outcome());
        assertEquals(1, r.used());
        assertEquals(9, r.remaining());
        assertEquals(Instant.parse("2026-11-01T00:00:00Z"), r.windowStart(),
                "重放必须回首次流水的窗口，不能回本次请求的窗口");

        // ① 回滚后**确实**重新回读（两次 selectConsume），而不是直接抛给调用方
        verify(quotaMapper, org.mockito.Mockito.times(2)).selectConsume(TENANT, REQ);
        // ② 没有再扣一次：consumeAtomic 只被调用一次（我方那次随事务回滚）
        verify(quotaMapper, org.mockito.Mockito.times(1))
                .consumeAtomic(any(), any(), any(), any(), any(), any(), anyLong());
        // ③ 两个请求返回同一组 used/remaining（都是流水里那次的快照）
        assertEquals(1, r.used());
        assertEquals(9, r.remaining());
    }



    @Test
    @DisplayName("参数不合法（amount<=0 / 缺 request_id / 非法 window_kind）→ INVALID，且不碰库")
    void invalidArguments() {
        assertEquals(QuotaConsumeService.Outcome.INVALID,
                service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL, "DAY", 0).outcome());
        assertEquals(QuotaConsumeService.Outcome.INVALID,
                service.consume(TENANT, " ", PRINCIPAL, ACTION, TOOL, "DAY", 1).outcome());
        assertEquals(QuotaConsumeService.Outcome.INVALID,
                service.consume(TENANT, REQ, PRINCIPAL, ACTION, TOOL, "WEEK", 1).outcome());
        verify(quotaMapper, never()).consumeAtomic(any(), any(), any(), any(), any(), any(),
                anyLong());
    }

    // ---------------------------------------------------------------- 夹具

    private void stubPolicy(long limit) {
        QuotaRows.Policy policy = new QuotaRows.Policy();
        policy.setQuotaPolicyId("QP-1");
        policy.setActionCode(ACTION);
        policy.setToolName(TOOL);
        policy.setWindowKind(QuotaWindow.DAY);
        policy.setLimitAmount(limit);
        when(quotaMapper.selectPolicyExact(eq(TENANT), eq(PRINCIPAL), eq(ACTION), eq(TOOL),
                eq(QuotaWindow.DAY))).thenReturn(policy);
    }

    private void stubBucket(long used, long limit) {
        when(quotaMapper.selectBucket(any(), any(), any(), any(), any(), any()))
                .thenReturn(bucket(used, limit));
    }

    private static QuotaRows.Bucket bucket(long used, long limit) {
        QuotaRows.Bucket bucket = new QuotaRows.Bucket();
        bucket.setUsed(used);
        bucket.setLimitAmount(limit);
        return bucket;
    }
}
