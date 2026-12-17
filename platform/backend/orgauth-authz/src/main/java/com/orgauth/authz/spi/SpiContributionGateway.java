package com.orgauth.authz.spi;

import com.orgauth.spi.ApproverCandidate;
import com.orgauth.spi.ApproverRequest;
import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ApproverResult;
import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.EvalContext;
import com.orgauth.spi.EvalRequest;
import com.orgauth.spi.EvalResult;
import com.orgauth.spi.ResourceRef;
import com.orgauth.spi.ScopeKind;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;
import com.orgauth.spi.SpiExtension;
import com.orgauth.spi.SubjectContext;
import com.orgauth.spi.SubjectRequest;
import com.orgauth.spi.SubjectResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 扩展点调用的<b>唯一</b>实现：加载 → 预算内调用 → 降级 → 审计。
 *
 * <p><b>包私有且不实现公开的调用入口</b>：内核只能通过 {@link PostIsolationGate#spi} 到达
 * {@link #collect}。这是 G7 的结构性保证，不是编码约定。</p>
 *
 * <p>四类降级（全部按收紧处理，绝不"跳过 SPI"）：
 * <ul>
 *   <li>超时 → 空集 / false / 空列表 / 身份不可用；</li>
 *   <li>异常 → 同上，原因写 {@code EXCEPTION:类型:消息}；</li>
 *   <li>返回 null → 同上，原因 {@code NULL_RESULT}；</li>
 *   <li>结果与请求声明的身份不一致 → 身份不可用，原因 {@code SUBJECT_*_MISMATCH}。</li>
 * </ul>
 */
final class SpiContributionGateway implements SpiContributor {

    private static final int DEFAULT_MAX_CANDIDATES = 100;
    private static final String SPI_SCOPE = "ScopeResolver";
    private static final String SPI_SUBJECT = "SubjectResolver";
    private static final String SPI_APPROVER = "ApproverResolver";
    private static final String SPI_CONDITION = "ConditionEvaluator";

    private final SpiRegistry registry;
    private final SpiInvocationExecutor executor;

    SpiContributionGateway(SpiRegistry registry, SpiInvocationExecutor executor) {
        this.registry = registry;
        this.executor = executor;
    }

    @Override
    public SpiContributions collect(SpiCallContext context) {
        // 缺少已解析身份时没有任何可算的东西：按"未参与"处理而不是抛异常，
        // 避免扩展框架自身把判定打挂（SPI 可用性不得影响判定可用性）。
        if (context == null || context.subject() == null) {
            return SpiContributions.absent();
        }
        List<SpiCallAudit> audits = new ArrayList<>(2);
        SpiContributions.ScopeContribution scope = scope(context, audits);
        SpiContributions.SubjectContribution subject = subject(context, audits);
        // 审批人 / 条件只在本次判定确实需要时调用：不调用就不进 spi_used，
        // 审计只记录真实参与的扩展点。
        SpiContributions.ApproverContribution approver = context.approval()
                ? approver(context, audits) : SpiContributions.ApproverContribution.none();
        SpiContributions.ConditionContribution condition = hasText(context.conditionExpression())
                ? condition(context, context.conditionExpression(), audits)
                : SpiContributions.ConditionContribution.none();
        return new SpiContributions(scope, subject, approver, condition, audits);
    }

    /**
     * 单条授权关系上的条件求值（v1.3 S2 时间窗）。
     *
     * <p>只调用 ConditionEvaluator，不重复调用 Scope/Subject/Approver；审计仍走同一套
     * {@link SpiCallAudit}（实现类 / 耗时 / 是否降级 / 原因），因此 {@code spi_used}
     * 能回答"这次时间窗求值花了多久、结果是什么"。</p>
     */
    @Override
    public SpiContributions evaluateCondition(SpiCallContext context, String expression) {
        if (context == null || context.subject() == null || !hasText(expression)) {
            return SpiContributions.absent();
        }
        List<SpiCallAudit> audits = new ArrayList<>(1);
        SpiContributions.ConditionContribution condition = condition(context, expression, audits);
        return new SpiContributions(SpiContributions.ScopeContribution.none(),
                SpiContributions.SubjectContribution.none(),
                SpiContributions.ApproverContribution.none(), condition, audits);
    }

    // ------------------------------------------------------------------
    // E1 范围
    // ------------------------------------------------------------------

    private SpiContributions.ScopeContribution scope(SpiCallContext context, List<SpiCallAudit> audits) {
        if (!registry.hasExternal(ScopeResolver.class)) {
            return SpiContributions.ScopeContribution.none();
        }
        ScopeResolver resolver = registry.active(ScopeResolver.class);
        ScopeRequest request = new ScopeRequest(context.tenantId(), context.dimensionCode(),
                context.dimensionConfig(), kernelSubject(context), context.resourceType(),
                context.resourceId(), orgIdOf(context), context.resourceAttrs(),
                context.asOf(), context.asKnownAt(), null);
        // 收紧值 = 空集：而不是"未参与"。这是 I4 的落点。
        SpiInvocation<ScopeResult> invocation = executor.call(
                () -> resolver.resolve(request), ScopeResult.empty("DEGRADED"));
        audits.add(audit(SPI_SCOPE, resolver, invocation));
        return toScope(invocation);
    }

    private static SpiContributions.ScopeContribution toScope(SpiInvocation<ScopeResult> invocation) {
        if (invocation.degraded()) {
            return SpiContributions.ScopeContribution.degraded(invocation.reason());
        }
        ScopeResult result = invocation.value();
        if (result == null || result.isAbsent() || result.kind() == ScopeKind.ABSENT) {
            return SpiContributions.ScopeContribution.none();
        }
        return switch (result.kind()) {
            case EMPTY -> SpiContributions.ScopeContribution.empty(result.reason());
            case SET_ALL -> SpiContributions.ScopeContribution.setAll(result.reason());
            // SET_IDS 为空时 ScopeResult 已收敛为 EMPTY；这里再兜一次，防止实现绕过工厂方法。
            case SET_IDS -> result.orgIds().isEmpty()
                    ? SpiContributions.ScopeContribution.empty("SET_IDS_EMPTY")
                    : SpiContributions.ScopeContribution.setIds(result.orgIds(), result.reason());
            case ABSENT -> SpiContributions.ScopeContribution.none();
        };
    }

    // ------------------------------------------------------------------
    // E2 身份
    // ------------------------------------------------------------------

    private SpiContributions.SubjectContribution subject(SpiCallContext context, List<SpiCallAudit> audits) {
        if (!registry.hasExternal(SubjectResolver.class)) {
            return SpiContributions.SubjectContribution.none();
        }
        SubjectResolver resolver = registry.active(SubjectResolver.class);
        SubjectRequest request = new SubjectRequest(context.tenantId(), context.subject().partyId(),
                context.subject().assignmentId(), context.asOf(), context.asKnownAt(),
                context.dimensionCode());
        SpiInvocation<SubjectContext> invocation = executor.call(
                () -> resolver.resolve(request), SubjectContext.none());
        audits.add(audit(SPI_SUBJECT, resolver, invocation));
        if (invocation.degraded()) {
            return SpiContributions.SubjectContribution.degraded(invocation.reason());
        }
        SubjectContext resolved = invocation.value();
        if (resolved == null || resolved.absent()) {
            return SpiContributions.SubjectContribution.none();
        }
        // 扩展不得改写调用方声明的身份：维度在 SubjectContext 里根本无处可写（类型保证），
        // 人与任职则在这里做一致性校验；不一致按失败处理（收紧），不采用扩展给的身份。
        if (!Objects.equals(resolved.partyId(), context.subject().partyId())) {
            return SpiContributions.SubjectContribution.degraded("SUBJECT_PARTY_MISMATCH");
        }
        String kernelAssignment = context.subject().assignmentId();
        if (kernelAssignment != null && !kernelAssignment.equals(resolved.assignmentId())) {
            return SpiContributions.SubjectContribution.degraded(
                    resolved.assignmentId() == null
                            ? "SUBJECT_ASSIGNMENT_MISSING" : "SUBJECT_ASSIGNMENT_MISMATCH");
        }
        return SpiContributions.SubjectContribution.confirmed();
    }

    // ------------------------------------------------------------------
    // E3 审批人
    // ------------------------------------------------------------------

    private SpiContributions.ApproverContribution approver(SpiCallContext context,
                                                           List<SpiCallAudit> audits) {
        if (!registry.hasExternal(ApproverResolver.class)) {
            return SpiContributions.ApproverContribution.none();
        }
        ApproverResolver resolver = registry.active(ApproverResolver.class);
        ApproverRequest request = new ApproverRequest(context.tenantId(), kernelSubject(context),
                new ResourceRef(context.resourceType(), context.resourceId(),
                        orgIdOf(context), null, null),
                context.action(), context.asOf(), DEFAULT_MAX_CANDIDATES);
        SpiInvocation<ApproverResult> invocation = executor.call(
                () -> resolver.resolve(request), ApproverResult.empty("DEGRADED"));
        audits.add(audit(SPI_APPROVER, resolver, invocation));
        if (invocation.degraded()) {
            return SpiContributions.ApproverContribution.degraded(invocation.reason());
        }
        ApproverResult result = invocation.value();
        if (result == null || result.absent()) {
            return SpiContributions.ApproverContribution.none();
        }
        List<String> candidates = new ArrayList<>();
        for (ApproverCandidate candidate : result.candidates()) {
            if (candidates.size() >= DEFAULT_MAX_CANDIDATES) {
                break;
            }
            candidates.add(candidate.assignmentId());
        }
        return SpiContributions.ApproverContribution.of(candidates, result.basisTrace());
    }

    // ------------------------------------------------------------------
    // E4 条件
    // ------------------------------------------------------------------

    private SpiContributions.ConditionContribution condition(SpiCallContext context,
                                                             String expression,
                                                             List<SpiCallAudit> audits) {
        if (!registry.hasExternal(ConditionEvaluator.class)) {
            // 显式条件存在却没有求值器：这是"求值失败"，按收紧 false 处理，
            // 不能返回 absent 让调用方误以为"这条授权没有条件"。
            return SpiContributions.ConditionContribution.degraded("NO_EVALUATOR");
        }
        ConditionEvaluator evaluator = registry.active(ConditionEvaluator.class);
        Map<String, String> subjectAttrs = new LinkedHashMap<>();
        subjectAttrs.put("party_id", context.subject().partyId());
        subjectAttrs.put("assignment_id", context.subject().assignmentId());
        subjectAttrs.put("org_unit_id", context.subject().orgUnitId());
        EvalContext evalContext = new EvalContext(subjectAttrs, context.resourceAttrs(), Map.of(),
                context.asOf());
        EvalRequest request = new EvalRequest(expression, evalContext,
                context.conditionDslVersion());
        // 求值失败/超时的收紧值是 false——绝不能 true。
        SpiInvocation<EvalResult> invocation = executor.call(
                () -> evaluator.evaluate(request), EvalResult.falseResult("DEGRADED", null));
        // 未降级时把求值结果写进 reason（spi_used 的字段集合是冻结的）：
        // 时间窗实现返回 WINDOW_MATCH / WINDOW_MISS，审计因此能回答"这条授权为什么没生效"。
        // reason 属于事实（条件真假），不是 ALLOW/DENY（I3）。
        EvalResult evaluated = invocation.value();
        String auditReason = invocation.degraded() ? invocation.reason()
                : evaluated == null ? null : evaluated.reason();
        audits.add(new SpiCallAudit(SPI_CONDITION, evaluator.implementationId(),
                invocation.ms(), invocation.degraded(), auditReason));
        if (invocation.degraded()) {
            return SpiContributions.ConditionContribution.degraded(invocation.reason());
        }
        EvalResult result = invocation.value();
        if (result == null || result.absent()) {
            return SpiContributions.ConditionContribution.none();
        }
        return SpiContributions.ConditionContribution.of(result.value(), result.reason());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static SpiCallAudit audit(String spi, SpiExtension implementation,
                                      SpiInvocation<?> invocation) {
        return new SpiCallAudit(spi, implementation.implementationId(),
                invocation.ms(), invocation.degraded(), invocation.reason());
    }

    /** 内核已解析的身份事实（不是 SPI 返回值），用于入参与一致性校验。 */
    private static SubjectContext kernelSubject(SpiCallContext context) {
        SpiCallContext.SessionFacts facts = context.subject();
        return SubjectContext.of(facts.partyId(), facts.assignmentId(),
                facts.legalEntityId(), facts.orgUnitId(), List.of(), "KERNEL");
    }

    private static String orgIdOf(SpiCallContext context) {
        return context.resourceAttrs().get("org_id");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
