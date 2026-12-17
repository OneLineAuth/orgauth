package com.orgauth.authz.spi;

import com.orgauth.authz.infra.IsolationUnitRow;

import java.time.Instant;
import java.util.Map;

/**
 * SPI 框架测试夹具。
 *
 * <p>放在 {@code authz.spi} 包内，是为了能构造包私有的 {@link SpiContributionGateway}
 * 与 {@link SpiInvocation}——它们对外不可见正是 G7 的要求，测试不该为了好写就把它们公开。</p>
 */
final class SpiTestSupport {

    static final String TENANT = "T-SPI";
    static final String PARTY = "P-SPI";
    static final String ASSIGNMENT = "ASG-SPI";
    static final String LEGAL_ENTITY = "LE-SPI";
    static final String SUBJECT_ORG = "OU-SUBJ";
    static final String RESOURCE_ORG = "OU-RES";
    static final String ACTION = "order:read";
    static final Instant NOW = Instant.parse("2026-11-16T03:00:00Z");

    private SpiTestSupport() {
    }

    static SpiCallContext checkContext() {
        return SpiCallContext.forCheck(TENANT, "D1",
                new SpiCallContext.SessionFacts(PARTY, ASSIGNMENT, LEGAL_ENTITY, SUBJECT_ORG),
                NOW, NOW, ACTION, "order", "O-1", Map.of("org_id", RESOURCE_ORG));
    }

    static SpiCallContext approvalContext() {
        SpiCallContext base = checkContext();
        return new SpiCallContext(base.tenantId(), base.dimensionCode(), Map.of(), base.subject(),
                base.asOf(), base.asKnownAt(), base.action(), base.resourceType(), base.resourceId(),
                base.resourceAttrs(), true, null, null);
    }

    static SpiCallContext conditionContext(String expression) {
        SpiCallContext base = checkContext();
        return new SpiCallContext(base.tenantId(), base.dimensionCode(), Map.of(), base.subject(),
                base.asOf(), base.asKnownAt(), base.action(), base.resourceType(), base.resourceId(),
                base.resourceAttrs(), false, expression, "1.0");
    }

    /** 走真实网关：加载 → 预算内调用 → 降级 → 审计。 */
    static SpiContributions collect(SpiRegistry registry, SpiInvocationExecutor executor,
                                    SpiCallContext context) {
        return new SpiContributionGateway(registry, executor).collect(context);
    }

    static IsolationUnitRow unit(String unitId, String path) {
        IsolationUnitRow row = new IsolationUnitRow();
        row.setIsolationUnitId(unitId);
        row.setIsolationPath(path);
        return row;
    }
}
