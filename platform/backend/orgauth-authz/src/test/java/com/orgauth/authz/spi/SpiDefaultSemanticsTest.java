package com.orgauth.authz.spi;

import com.orgauth.spi.ApproverRequest;
import com.orgauth.spi.ApproverResult;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.EvalRequest;
import com.orgauth.spi.EvalResult;
import com.orgauth.spi.ScopeKind;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;
import com.orgauth.spi.SubjectContext;
import com.orgauth.spi.SubjectRequest;
import com.orgauth.spi.SubjectResolver;
import com.orgauth.spi.defaults.DefaultApproverResolver;
import com.orgauth.spi.defaults.DefaultConditionEvaluator;
import com.orgauth.spi.defaults.DefaultScopeResolver;
import com.orgauth.spi.defaults.DefaultSubjectResolver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 默认实现语义 = <b>无扩展</b>（不是空集、不是 false、不是空审批人列表）。
 *
 * <p>这个区别是整个 v1.3 S1 最容易被写错的一处：
 * <ul>
 *   <li>默认范围 = {@code ABSENT} → 内核保持既有范围解释 → 判定与 v1.2 完全一致；</li>
 *   <li>若默认 = {@code EMPTY} → 升级后所有存量租户立刻全部被拒；</li>
 *   <li>若默认 = {@code SET_ALL} → 绕过全部范围策略，是越权。</li>
 * </ul>
 * 同理，默认条件不能返回 {@code falseResult}：那会把"没有求值器"记成"求值为假"，
 * 审计从此无法区分这两件事。</p>
 */
class SpiDefaultSemanticsTest {

    private SpiInvocationExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new SpiInvocationExecutor(SpiInvocationExecutor.DEFAULT_TIMEOUT_MS);
    }

    @AfterEach
    void tearDown() {
        executor.close();
    }

    @Test
    @DisplayName("空注册表：四个扩展点全部 absent，且不产生任何 spi_used 审计条目")
    void emptyRegistryProducesAbsentContributionsWithoutAudit() {
        SpiContributions contributions = SpiTestSupport.collect(SpiRegistry.defaults(), executor,
                SpiTestSupport.checkContext());

        assertTrue(contributions.scope().absent());
        assertTrue(contributions.subject().absent());
        assertTrue(contributions.approver().absent());
        assertTrue(contributions.condition().absent());
        assertFalse(contributions.scope().denies(), "默认实现不得收紧（否则存量租户全被拒）");
        assertFalse(contributions.subject().denies());
        assertTrue(contributions.audits().isEmpty(), "未参与判定就不该写 spi_used");
    }

    @Test
    @DisplayName("默认 ScopeResolver 返回 ABSENT（不是 EMPTY、不是 SET_ALL）")
    void defaultScopeResolverReturnsAbsent() {
        ScopeResult result = new DefaultScopeResolver().resolve(new ScopeRequest(
                "T", "D1", null, null, "order", "O-1", "OU-1", null, null, null, null));

        assertEquals(ScopeKind.ABSENT, result.kind());
        assertTrue(result.orgIds().isEmpty());
        assertTrue(new DefaultScopeResolver().builtIn());
    }

    @Test
    @DisplayName("默认 SubjectResolver 返回 absent 的身份上下文（不复制内核解析逻辑）")
    void defaultSubjectResolverReturnsAbsentContext() {
        SubjectContext context = new DefaultSubjectResolver().resolve(
                new SubjectRequest("T", "P", "ASG", null, null, "D1"));

        assertTrue(context.absent());
        assertTrue(context.concurrentAssignmentIds().isEmpty());
        assertEquals("NO_EXTENSION", context.resolvedBy());
    }

    @Test
    @DisplayName("默认 ApproverResolver 返回 absent（区别于「算过但没人可批」）")
    void defaultApproverResolverReturnsAbsent() {
        ApproverResult result = new DefaultApproverResolver().resolve(new ApproverRequest(
                "T", null, null, "order:approve", null, 100));

        assertTrue(result.absent());
        assertTrue(result.candidates().isEmpty());
    }

    @Test
    @DisplayName("默认 ConditionEvaluator 返回 absent 且 value=false（不是 falseResult）")
    void defaultConditionEvaluatorReturnsAbsent() {
        EvalResult result = new DefaultConditionEvaluator().evaluate(new EvalRequest(
                "amount < 1000", null, "1.0"));

        assertTrue(result.absent());
        assertFalse(result.value());
        // absent 与 falseResult 的可区分性：后者 reason 是业务/失败原因，前者是 NO_EXTENSION
        assertEquals("NO_EXTENSION", result.reason());
    }

    @Test
    @DisplayName("禁用型 contributor（v1.2 兼容构造器）不调用、不审计")
    void disabledContributorNeverParticipates() {
        SpiContributions contributions = SpiContributor.disabled()
                .collect(SpiTestSupport.checkContext());

        assertTrue(contributions.scope().absent());
        assertTrue(contributions.audits().isEmpty());
    }
}
