package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * 一条待落库的鉴权决策日志（ADR-018 §3）。
 *
 * <p>为什么单独建模：异步批量写需要在请求线程里把"当时的所有事实"冻结成一个对象，
 * 后台线程再一次性多行 INSERT；不能再依赖请求线程的 ThreadLocal（CallerContext）或
 * 事务上下文。字段与 {@code authz_decision_log} 一一对应，语义见
 * {@link AuthzDecisionLogMapper}。</p>
 */
public class DecisionLogEntry {

    private String logId;
    private String tenantId;
    private String partyId;
    private String payload;
    private String decision;
    private int latencyMs;
    private long policyVersion;
    private String traceId;
    private String actorId;
    private Instant now;
    private String clientId;
    private String decisionPath;
    private Instant asOf;
    private Instant asKnownAt;
    private String actionCode;
    private String subjectIsolationUnitId;
    private String resourceIsolationUnitId;
    private String penetrationGrantId;
    private String collectionId;
    private Integer collectionVersion;
    private Integer filteredOutCount;
    private String spiUsed;
    /** ADR-019 / V35：会话任职的 position_id（可空）。 */
    private String positionId;
    /** ADR-019 / V35：命中来源 JSON 数组（如 ["ASSIGNMENT","POSITION"]，可空）。 */
    private String grantSources;
    /** Agent 与委托 / V38：Agent 主体（普通请求为 null）。 */
    private String agentId;
    /** Agent 与委托 / V38：被代表的 party（普通请求为 null）。 */
    private String onBehalfOf;
    /** Agent 与委托 / V38：命中的委托行（委托解析失败时为 null）。 */
    private String delegationId;
    /** 审批闸门 / V40：审批工单（仅 REQUIRE_APPROVAL 非空）。 */
    private String approvalTicketId;

    public String getLogId() { return logId; }
    public void setLogId(String logId) { this.logId = logId; }

    public String getTenantId() { return tenantId; }
    public void setTenantId(String tenantId) { this.tenantId = tenantId; }

    public String getPartyId() { return partyId; }
    public void setPartyId(String partyId) { this.partyId = partyId; }

    public String getPayload() { return payload; }
    public void setPayload(String payload) { this.payload = payload; }

    public String getDecision() { return decision; }
    public void setDecision(String decision) { this.decision = decision; }

    public int getLatencyMs() { return latencyMs; }
    public void setLatencyMs(int latencyMs) { this.latencyMs = latencyMs; }

    public long getPolicyVersion() { return policyVersion; }
    public void setPolicyVersion(long policyVersion) { this.policyVersion = policyVersion; }

    public String getTraceId() { return traceId; }
    public void setTraceId(String traceId) { this.traceId = traceId; }

    public String getActorId() { return actorId; }
    public void setActorId(String actorId) { this.actorId = actorId; }

    public Instant getNow() { return now; }
    public void setNow(Instant now) { this.now = now; }

    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }

    public String getDecisionPath() { return decisionPath; }
    public void setDecisionPath(String decisionPath) { this.decisionPath = decisionPath; }

    public Instant getAsOf() { return asOf; }
    public void setAsOf(Instant asOf) { this.asOf = asOf; }

    public Instant getAsKnownAt() { return asKnownAt; }
    public void setAsKnownAt(Instant asKnownAt) { this.asKnownAt = asKnownAt; }

    public String getActionCode() { return actionCode; }
    public void setActionCode(String actionCode) { this.actionCode = actionCode; }

    public String getSubjectIsolationUnitId() { return subjectIsolationUnitId; }
    public void setSubjectIsolationUnitId(String v) { this.subjectIsolationUnitId = v; }

    public String getResourceIsolationUnitId() { return resourceIsolationUnitId; }
    public void setResourceIsolationUnitId(String v) { this.resourceIsolationUnitId = v; }

    public String getPenetrationGrantId() { return penetrationGrantId; }
    public void setPenetrationGrantId(String v) { this.penetrationGrantId = v; }

    public String getCollectionId() { return collectionId; }
    public void setCollectionId(String collectionId) { this.collectionId = collectionId; }

    public Integer getCollectionVersion() { return collectionVersion; }
    public void setCollectionVersion(Integer collectionVersion) { this.collectionVersion = collectionVersion; }

    public Integer getFilteredOutCount() { return filteredOutCount; }
    public void setFilteredOutCount(Integer filteredOutCount) { this.filteredOutCount = filteredOutCount; }

    public String getSpiUsed() { return spiUsed; }
    public void setSpiUsed(String spiUsed) { this.spiUsed = spiUsed; }

    public String getPositionId() { return positionId; }
    public void setPositionId(String positionId) { this.positionId = positionId; }

    public String getGrantSources() { return grantSources; }
    public void setGrantSources(String grantSources) { this.grantSources = grantSources; }

    public String getAgentId() { return agentId; }
    public void setAgentId(String agentId) { this.agentId = agentId; }

    public String getOnBehalfOf() { return onBehalfOf; }
    public void setOnBehalfOf(String onBehalfOf) { this.onBehalfOf = onBehalfOf; }

    public String getDelegationId() { return delegationId; }
    public void setDelegationId(String delegationId) { this.delegationId = delegationId; }

    public String getApprovalTicketId() { return approvalTicketId; }
    public void setApprovalTicketId(String approvalTicketId) { this.approvalTicketId = approvalTicketId; }
}
