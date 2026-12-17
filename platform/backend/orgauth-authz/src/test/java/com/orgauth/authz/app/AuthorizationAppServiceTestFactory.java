package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.AgentDelegationMapper;
import com.orgauth.authz.spi.SpiContributor;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.FieldAccessRuleMapper;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.ParamConstraintMapper;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.time.ClockProvider;

/**
 * 测试专用装配：把原先散落在生产类里的 8 个兼容构造器集中到这里。
 *
 * <p>生产装配只有 {@link AuthorizationAppService} 的 {@code @Autowired} 构造器；
 * 测试按需选择能力组合，未提供的依赖使用安全默认值（禁用 SPI / 禁用配额 / 同步日志）。</p>
 */
public final class AuthorizationAppServiceTestFactory {

    private AuthorizationAppServiceTestFactory() {
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, IdGenerator idGenerator,
                                          ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper,
                DecisionLogWriter.synchronous(logMapper), idGenerator, ownershipMapper, explicitDenyMapper,
                sessionResolution, isolationMapper, auditTrail, collectionMapper,
                null, SpiContributor.disabled(), null, null, null, QuotaService.disabled());
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, IdGenerator idGenerator,
                                          ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper,
                                          AgentDelegationMapper agentDelegationMapper) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper,
                DecisionLogWriter.synchronous(logMapper), idGenerator, ownershipMapper, explicitDenyMapper,
                sessionResolution, isolationMapper, auditTrail, collectionMapper,
                null, SpiContributor.disabled(), agentDelegationMapper, null, null, QuotaService.disabled());
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, IdGenerator idGenerator,
                                          ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper, SpiContributor spiContributor) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper,
                DecisionLogWriter.synchronous(logMapper), idGenerator, ownershipMapper, explicitDenyMapper,
                sessionResolution, isolationMapper, auditTrail, collectionMapper,
                null, spiContributor, null, null, null, QuotaService.disabled());
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, IdGenerator idGenerator,
                                          ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper,
                                          FieldAccessRuleMapper fieldAccessRuleMapper,
                                          SpiContributor spiContributor) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper,
                DecisionLogWriter.synchronous(logMapper), idGenerator, ownershipMapper, explicitDenyMapper,
                sessionResolution, isolationMapper, auditTrail, collectionMapper,
                fieldAccessRuleMapper, spiContributor, null, null, null, QuotaService.disabled());
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, DecisionLogWriter decisionLogWriter,
                                          IdGenerator idGenerator, ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper,
                                          FieldAccessRuleMapper fieldAccessRuleMapper,
                                          SpiContributor spiContributor) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper, decisionLogWriter, idGenerator,
                ownershipMapper, explicitDenyMapper, sessionResolution, isolationMapper, auditTrail,
                collectionMapper, fieldAccessRuleMapper, spiContributor, null, null, null, QuotaService.disabled());
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, IdGenerator idGenerator,
                                          ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper,
                                          FieldAccessRuleMapper fieldAccessRuleMapper,
                                          AgentDelegationMapper agentDelegationMapper) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper,
                DecisionLogWriter.synchronous(logMapper), idGenerator, ownershipMapper, explicitDenyMapper,
                sessionResolution, isolationMapper, auditTrail, collectionMapper,
                fieldAccessRuleMapper, SpiContributor.disabled(), agentDelegationMapper, null, null, QuotaService.disabled());
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, IdGenerator idGenerator,
                                          ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper,
                                          FieldAccessRuleMapper fieldAccessRuleMapper,
                                          AgentDelegationMapper agentDelegationMapper,
                                          ParamConstraintMapper paramConstraintMapper,
                                          ApprovalGate approvalGate, QuotaService quotaService) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper,
                DecisionLogWriter.synchronous(logMapper), idGenerator, ownershipMapper, explicitDenyMapper,
                sessionResolution, isolationMapper, auditTrail, collectionMapper,
                fieldAccessRuleMapper, SpiContributor.disabled(), agentDelegationMapper,
                paramConstraintMapper, approvalGate, quotaService);
    }

    public static AuthorizationAppService create(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                          AuthzDecisionLogMapper logMapper, IdGenerator idGenerator,
                                          ResourceOwnershipMapper ownershipMapper,
                                          ExplicitDenyMapper explicitDenyMapper,
                                          SessionResolutionService sessionResolution,
                                          IsolationMapper isolationMapper, AuditTrail auditTrail,
                                          CollectionMapper collectionMapper,
                                          FieldAccessRuleMapper fieldAccessRuleMapper,
                                          AgentDelegationMapper agentDelegationMapper,
                                          ParamConstraintMapper paramConstraintMapper) {
        return new AuthorizationAppService(mapper, clock, objectMapper, logMapper,
                DecisionLogWriter.synchronous(logMapper), idGenerator, ownershipMapper,
                explicitDenyMapper, sessionResolution, isolationMapper, auditTrail, collectionMapper,
                fieldAccessRuleMapper, SpiContributor.disabled(), agentDelegationMapper,
                paramConstraintMapper, null, QuotaService.disabled());
    }
}
