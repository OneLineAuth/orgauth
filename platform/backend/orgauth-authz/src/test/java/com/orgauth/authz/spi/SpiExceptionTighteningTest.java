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
 * 验收 3：<b>SPI 抛异常 → 收紧</b>（同超时），记录原因，不中断请求。
 *
 * <p>为什么异常必须与超时同一语义：客户代码里 {@code NullPointerException} 是最常见的失败，
 * 如果异常能穿透到判定层，一次扩展 bug 就会把整个 {@code /check} 打成 500——
 * 而 500 在前端往往被当作"暂时不可用"重试，反而绕过了 DENY。所以异常必须被吸收成收紧值。</p>
 */
class SpiExceptionTighteningTest {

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
    @DisplayName("ScopeResolver 抛异常 → 空集 + 原因带异常类型，不冒泡")
    void scopeExceptionTightensToEmpty() {
        ScopeResolver boom = request -> {
            throw new IllegalStateException("外部口径服务不可用");
        };
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(boom), List.of(), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());

        assertTrue(contributions.scope().degraded());
        assertTrue(contributions.scope().empty());
        assertTrue(contributions.scope().reason().startsWith("EXCEPTION:IllegalStateException"),
                contributions.scope().reason());
        assertTrue(contributions.scope().reason().contains("外部口径服务不可用"),
                "降级原因要能排障：" + contributions.scope().reason());
    }

    @Test
    @DisplayName("ConditionEvaluator 抛异常 → false（收紧），原因留痕")
    void conditionExceptionTightensToFalse() {
        ConditionEvaluator boom = request -> {
            throw new IllegalArgumentException("bad dsl");
        };
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(), List.of(), List.of(boom)),
                executor, SpiTestSupport.conditionContext("broken("));

        assertTrue(contributions.condition().degraded());
        assertFalse(contributions.condition().value());
        assertTrue(contributions.condition().reason().contains("IllegalArgumentException"));
    }

    @Test
    @DisplayName("ApproverResolver 抛异常 → 空列表 + degraded，不返回「默认审批人」")
    void approverExceptionTightensToEmptyList() {
        ApproverResolver boom = request -> {
            throw new RuntimeException("org service timeout");
        };
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(), List.of(boom), List.of()),
                executor, SpiTestSupport.approvalContext());

        assertTrue(contributions.approver().degraded());
        assertTrue(contributions.approver().candidateAssignmentIds().isEmpty());
    }

    @Test
    @DisplayName("返回 null → 与异常同等级（NULL_RESULT），不得当成「无限制」")
    void nullResultIsTreatedAsFailure() {
        ScopeResolver nullScope = request -> null;
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(nullScope), List.of(), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());

        assertTrue(contributions.scope().degraded());
        assertEquals("NULL_RESULT", contributions.scope().reason());
        assertTrue(contributions.scope().empty());
    }

    @Test
    @DisplayName("返回 SET_IDS 但集合为空 → 收敛为 EMPTY（不得被下游当 no-op 放行）")
    void emptySetIdsCollapseToEmptyScope() {
        ScopeResolver emptyIds = request -> ScopeResult.setIds(List.of(), "demo");
        assertEquals(com.orgauth.spi.ScopeKind.EMPTY,
                emptyIds.resolve(null).kind());

        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(emptyIds), List.of(), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());
        assertTrue(contributions.scope().empty());
        assertFalse(contributions.scope().degraded());
    }

    @Test
    @DisplayName("SubjectResolver 改写 party / 丢失任职 → 收紧为不可用（不采用扩展给的身份）")
    void subjectMismatchIsTightened() {
        SubjectResolver wrongParty = request -> SubjectContext.of("P-OTHER",
                SpiTestSupport.ASSIGNMENT, SpiTestSupport.LEGAL_ENTITY,
                SpiTestSupport.SUBJECT_ORG, List.of(), "demo");
        SpiContributions a = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(wrongParty), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());
        assertTrue(a.subject().denies());
        assertEquals("SUBJECT_PARTY_MISMATCH", a.subject().reason());

        SubjectResolver missingAssignment = request -> SubjectContext.of(
                SpiTestSupport.PARTY, null, SpiTestSupport.LEGAL_ENTITY,
                SpiTestSupport.SUBJECT_ORG, List.of(), "demo");
        SpiContributions b = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(missingAssignment), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());
        assertTrue(b.subject().denies());
        assertEquals("SUBJECT_ASSIGNMENT_MISSING", b.subject().reason());
    }

    @Test
    @DisplayName("SubjectResolver 正常确认 → 不降级、不拒绝")
    void subjectConfirmedIsNotDegraded() {
        SubjectResolver echo = request -> SubjectContext.of(request.partyId(),
                request.actingAssignmentId(), SpiTestSupport.LEGAL_ENTITY,
                SpiTestSupport.SUBJECT_ORG, List.of(), "demo");
        SpiContributions contributions = SpiTestSupport.collect(
                new SpiRegistry(List.of(), List.of(echo), List.of(), List.of()),
                executor, SpiTestSupport.checkContext());

        assertFalse(contributions.subject().absent());
        assertFalse(contributions.subject().denies());
    }
}
