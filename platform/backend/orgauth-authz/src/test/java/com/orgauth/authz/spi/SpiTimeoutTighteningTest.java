package com.orgauth.authz.spi;

import com.orgauth.spi.ApproverRequest;
import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ApproverResult;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.EvalRequest;
import com.orgauth.spi.EvalResult;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;
import com.orgauth.spi.SubjectContext;
import com.orgauth.spi.SubjectRequest;
import com.orgauth.spi.SubjectResolver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验收 2：<b>SPI 超时 → 收紧</b>（不是"跳过该 SPI"）。
 *
 * <p>任务的措辞是"按收紧处理，不得回落到跳过该 SPI"。区别很关键：
 * 跳过 = 内核用自己的逻辑补位，结果可能与扩展意图相反（扩展在收紧，内核在放宽）；
 * 收紧 = 明确地按空集 / false / 空列表处理。<b>宁可少给权限，不可多给。</b></p>
 *
 * <p>用 30ms 预算 + 500ms 睡眠构造确定性的超时，避免依赖机器负载。</p>
 */
class SpiTimeoutTighteningTest {

    private static final long BUDGET_MS = 30L;
    private static final long SLEEP_MS = 500L;

    private SpiInvocationExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new SpiInvocationExecutor(BUDGET_MS);
    }

    @AfterEach
    void tearDown() {
        executor.close();
    }

    @Test
    @DisplayName("ScopeResolver 超时 → 空集（degraded=true），不是 absent（不跳过）")
    void scopeTimeoutTightensToEmpty() {
        ScopeResolver slow = new SlowScope();
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(slow), List.of(), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());

        SpiContributions.ScopeContribution scope = contributions.scope();
        assertTrue(scope.degraded(), "超时必须标记降级");
        assertTrue(scope.empty(), "降级结果必须是空集（收紧）");
        assertFalse(scope.absent(), "绝不能退化成「未参与」——那就是跳过该 SPI");
        assertTrue(scope.denies(), "空集必须导致拒绝");
        assertEquals(1, contributions.audits().size());
        SpiCallAudit audit = contributions.audits().get(0);
        assertEquals("ScopeResolver", audit.spi());
        assertEquals("slow-scope", audit.impl());
        assertTrue(audit.degraded());
        assertTrue(audit.reason().startsWith("TIMEOUT"), audit.reason());
        assertTrue(audit.ms() >= BUDGET_MS, "耗时必须 >= 预算：" + audit.ms());
    }

    @Test
    @DisplayName("ConditionEvaluator 超时 → false（绝不 true）")
    void conditionTimeoutTightensToFalse() {
        ConditionEvaluator slow = new SlowCondition();
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(), List.of(), List.of(slow)),
                executor, SpiTestSupport.conditionContext("amount < 1000"));

        SpiContributions.ConditionContribution condition = contributions.condition();
        assertTrue(condition.degraded());
        assertFalse(condition.value(), "求值失败必须是 false——true 会让条件变成绕过授权");
        assertTrue(condition.reason().startsWith("TIMEOUT"), condition.reason());
    }

    @Test
    @DisplayName("ApproverResolver 超时 → 空列表 + degraded（调用方转人工）")
    void approverTimeoutTightensToEmptyList() {
        ApproverResolver slow = new SlowApprover();
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(), List.of(slow), List.of()),
                executor, SpiTestSupport.approvalContext());

        SpiContributions.ApproverContribution approver = contributions.approver();
        assertTrue(approver.degraded());
        assertTrue(approver.candidateAssignmentIds().isEmpty(), "超时不得返回任何审批人");
        assertTrue(approver.reason().startsWith("TIMEOUT"), approver.reason());
    }

    @Test
    @DisplayName("SubjectResolver 超时 → 不可用（denies），不得回落到内置解析")
    void subjectTimeoutTightensToUnavailable() {
        SubjectResolver slow = new SlowSubject();
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(slow), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());

        assertTrue(contributions.subject().degraded());
        assertTrue(contributions.subject().denies(), "身份解析失败必须收紧为拒绝");
        assertFalse(contributions.subject().absent(), "不得当成「没有扩展」");
    }

    @Test
    @DisplayName("未超时的正常调用：degraded=false，耗时被记录")
    void fastCallIsAuditedWithoutDegradation() {
        ScopeResolver fast = request -> ScopeResult.empty("DEMO_EMPTY");
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(fast), List.of(), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());

        SpiCallAudit audit = contributions.audits().get(0);
        assertFalse(audit.degraded());
        assertTrue(audit.ms() >= 0);
        assertTrue(audit.reason() == null || !audit.reason().startsWith("TIMEOUT"));
        assertTrue(contributions.scope().empty());
        assertFalse(contributions.scope().degraded());
    }

    // ------------------------------------------------------------------
    // Demo 实现：只用于构造超时，不含任何业务语义
    // ------------------------------------------------------------------

    private static void sleepQuietly() {
        try {
            Thread.sleep(SLEEP_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class SlowScope implements ScopeResolver {
        @Override
        public ScopeResult resolve(ScopeRequest request) {
            sleepQuietly();
            return ScopeResult.setAll("TOO_LATE");
        }

        @Override
        public String implementationId() {
            return "slow-scope";
        }
    }

    private static final class SlowCondition implements ConditionEvaluator {
        @Override
        public EvalResult evaluate(EvalRequest request) {
            sleepQuietly();
            return EvalResult.of(true, List.of("amount"), "1.0");
        }

        @Override
        public String implementationId() {
            return "slow-condition";
        }
    }

    private static final class SlowApprover implements ApproverResolver {
        @Override
        public ApproverResult resolve(ApproverRequest request) {
            sleepQuietly();
            return ApproverResult.empty("TOO_LATE");
        }

        @Override
        public String implementationId() {
            return "slow-approver";
        }
    }

    private static final class SlowSubject implements SubjectResolver {
        @Override
        public SubjectContext resolve(SubjectRequest request) {
            sleepQuietly();
            return SubjectContext.of(SpiTestSupport.PARTY, SpiTestSupport.ASSIGNMENT,
                    SpiTestSupport.LEGAL_ENTITY, SpiTestSupport.SUBJECT_ORG, List.of(), "demo");
        }

        @Override
        public String implementationId() {
            return "slow-subject";
        }
    }
}
