package com.orgauth.authz.app;

import com.orgauth.authz.infra.QuotaMapper;
import com.orgauth.authz.infra.QuotaRows;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 配额只读查询（契约 §5.4.3 / §5.4.5 / §5.4.10）。
 *
 * <p>本组用例的重点不是"算出 remaining"，而是三条**不会被断言之外的东西发现**的规则：</p>
 * <ol>
 *   <li><b>/check 绝不建桶</b>：`ensureBucket` 一次都不能被调用；</li>
 *   <li><b>桶存在时 limit 取桶的快照</b>，不取 policy 的当前值（§5.4.5）；</li>
 *   <li>桶不存在时 limit 取 policy 的当前值，且**不冻结**（不建桶）。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuotaServiceTest {

    private static final String TENANT = "T-Q";
    private static final String PRINCIPAL = "P-AGENT1";
    private static final String ACTION = "tool:call";
    private static final String TOOL = "mail.send";
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

    @Mock private QuotaMapper quotaMapper;
    @Mock private ClockProvider clock;

    private QuotaService service;

    @BeforeEach
    void setUp() {
        lenient().when(clock.now()).thenReturn(NOW);
        service = new QuotaService(quotaMapper, clock, new QuotaWindowResolver(quotaMapper));
    }

    @Test
    @DisplayName("无配额配置 → 返回 null（未配置=无限制，调用方不得 DENY）")
    void noPolicyReturnsNull() {
        assertNull(service.peek(TENANT, PRINCIPAL, ACTION, TOOL));
    }

    @Test
    @DisplayName("有 policy、桶不存在 → used=0、limit 取 policy 当前值，且**不建桶**")
    void bucketAbsentUsesPolicyWithoutCreatingBucket() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, TOOL, QuotaWindow.DAY))
                .thenReturn(policy(1000));

        QuotaService.Info info = service.peek(TENANT, PRINCIPAL, ACTION, TOOL);

        assertEquals(0, info.used());
        assertEquals(1000, info.limit());
        assertEquals(1000, info.remaining());
        assertFalse(info.wouldExceed());
        // 核心断言：/check 只读，绝不建桶
        verify(quotaMapper, never()).ensureBucket(any(), any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyLong());
        verify(quotaMapper, never()).consumeAtomic(any(), any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    @DisplayName("#14 桶存在 → limit 取**桶的快照**，policy 调大也不影响本窗口")
    void bucketLimitWinsOverPolicy() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, TOOL, QuotaWindow.DAY))
                .thenReturn(policy(5000));            // 配置已调大到 5000
        QuotaRows.Bucket bucket = new QuotaRows.Bucket();
        bucket.setUsed(90);
        bucket.setLimitAmount(100);                   // 建桶时快照是 100
        when(quotaMapper.selectBucket(eq(TENANT), eq(PRINCIPAL), eq(ACTION), eq(TOOL),
                eq(QuotaWindow.DAY), any())).thenReturn(bucket);

        QuotaService.Info info = service.peek(TENANT, PRINCIPAL, ACTION, TOOL);

        assertEquals(100, info.limit(), "必须用桶的快照 100，而不是 policy 的 5000");
        assertEquals(90, info.used());
        assertEquals(10, info.remaining());
    }

    @Test
    @DisplayName("精确规则未命中 → 回退默认规则（principal IS NULL）")
    void fallsBackToDefaultRule() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, TOOL, QuotaWindow.DAY))
                .thenReturn(null);
        QuotaRows.Policy defaultRule = policy(50);
        defaultRule.setDefaultRule(true);
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, TOOL, QuotaWindow.DAY))
                .thenReturn(defaultRule);

        QuotaService.Info info = service.peek(TENANT, PRINCIPAL, ACTION, TOOL);

        assertEquals(50, info.limit());
        assertEquals(50, info.remaining());
        assertEquals(QuotaWindowResolver.LEVEL_SHARED_TOOL, info.ruleLevel(),
                "命中的是级 3（共享的工具规则），必须能说清规则从哪级来");
    }

    @Test
    @DisplayName("级 4 汇总规则（tool_name=''）→ 桶按规则键 '' 读，不能读请求工具名的旧桶")
    void summaryRuleReadsBucketByRuleTool() {
        QuotaRows.Policy summary = policy(20);
        summary.setToolName("");
        summary.setDefaultRule(true);
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, "", QuotaWindow.DAY))
                .thenReturn(summary);

        QuotaService.Info info = service.peek(TENANT, PRINCIPAL, ACTION, TOOL);

        assertEquals(20, info.limit());
        assertEquals(20, info.remaining());
        assertEquals(QuotaWindowResolver.LEVEL_SHARED_ACTION, info.ruleLevel());
        // 关键：读的是 '' 的桶（跨工具累计），不是 mail.send 的桶
        verify(quotaMapper).selectBucket(TENANT, PRINCIPAL, ACTION, "", QuotaWindow.DAY,
                java.time.Instant.parse("2026-12-07T00:00:00Z"));
        verify(quotaMapper, never()).selectBucket(any(), any(), any(), eq(TOOL), any(), any());
    }

    @Test
    @DisplayName("用完 → wouldExceed=true、remaining=0（第 4 次必须失败）")
    void exhaustedQuota() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, TOOL, QuotaWindow.DAY))
                .thenReturn(policy(3));
        QuotaRows.Bucket bucket = new QuotaRows.Bucket();
        bucket.setUsed(3);
        bucket.setLimitAmount(3);
        when(quotaMapper.selectBucket(any(), any(), any(), any(), any(), any())).thenReturn(bucket);

        QuotaService.Info info = service.peek(TENANT, PRINCIPAL, ACTION, TOOL);

        assertEquals(0, info.remaining());
        assertTrue(info.wouldExceed());
        assertEquals("tool:call/mail.send 3/3", info.reasonDetail());
    }

    @Test
    @DisplayName("DAY 未配置 → 继续尝试 MONTH（顺序固定，不随机）")
    void triesMonthAfterDay() {
        when(quotaMapper.selectPolicyExact(any(), any(), any(), any(), eq(QuotaWindow.DAY)))
                .thenReturn(null);
        when(quotaMapper.selectPolicyDefault(any(), any(), any(), eq(QuotaWindow.DAY)))
                .thenReturn(null);
        when(quotaMapper.selectPolicyExact(any(), any(), any(), any(), eq(QuotaWindow.MONTH)))
                .thenReturn(policy(200));

        QuotaService.Info info = service.peek(TENANT, PRINCIPAL, ACTION, TOOL);

        assertEquals(QuotaWindow.MONTH, info.windowKind());
        assertEquals(200, info.limit());
        assertEquals(Instant.parse("2026-12-31T00:00:00Z").plusSeconds(86400), info.windowEnd());
    }

    private static QuotaRows.Policy policy(long limit) {
        QuotaRows.Policy policy = new QuotaRows.Policy();
        policy.setQuotaPolicyId("QP-1");
        policy.setActionCode(ACTION);
        policy.setToolName(TOOL);
        policy.setWindowKind(QuotaWindow.DAY);
        policy.setLimitAmount(limit);
        return policy;
    }
}
