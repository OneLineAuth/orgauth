package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * {@code orgauth_authz.agent_delegation} 的行投影（Agent 与委托）。
 *
 * <p><b>为什么把"过期"和"未生效"都带回来：</b>判定必须能区分
 * "委托根本没建"（{@code DELEGATION_NOT_FOUND}）与"建了但不在有效期"
 * （{@code DELEGATION_EXPIRED}）——两者对现场的动作完全不同（补授权 vs 续期）。
 * 若 SQL 里直接过滤 valid 轴，这两种情况在 Java 侧就无法区分了。</p>
 *
 * <p>因此查询只按"租户 + agent + 委托人 + 认知轴"取候选，valid 轴判断留在
 * {@link #effectiveAt} 里做。</p>
 */
public class AgentDelegationRow {

    private String delegationId;
    private String agentId;
    private String onBehalfOf;
    private String actingAssignmentId;
    private String grantedBy;
    private String reason;
    private String status;
    private Instant validFrom;
    private Instant validTo;
    private Instant transactionFrom;
    private Instant transactionTo;

    /** 委托在业务时点上是否生效（闭开区间：[validFrom, validTo)）。 */
    public boolean effectiveAt(Instant asOf) {
        return validFrom != null && validTo != null
                && !asOf.isBefore(validFrom) && asOf.isBefore(validTo);
    }

    public String getDelegationId() { return delegationId; }
    public void setDelegationId(String v) { this.delegationId = v; }

    public String getAgentId() { return agentId; }
    public void setAgentId(String v) { this.agentId = v; }

    public String getOnBehalfOf() { return onBehalfOf; }
    public void setOnBehalfOf(String v) { this.onBehalfOf = v; }

    public String getActingAssignmentId() { return actingAssignmentId; }
    public void setActingAssignmentId(String v) { this.actingAssignmentId = v; }

    public String getGrantedBy() { return grantedBy; }
    public void setGrantedBy(String v) { this.grantedBy = v; }

    public String getReason() { return reason; }
    public void setReason(String v) { this.reason = v; }

    public String getStatus() { return status; }
    public void setStatus(String v) { this.status = v; }

    public Instant getValidFrom() { return validFrom; }
    public void setValidFrom(Instant v) { this.validFrom = v; }

    public Instant getValidTo() { return validTo; }
    public void setValidTo(Instant v) { this.validTo = v; }

    public Instant getTransactionFrom() { return transactionFrom; }
    public void setTransactionFrom(Instant v) { this.transactionFrom = v; }

    public Instant getTransactionTo() { return transactionTo; }
    public void setTransactionTo(Instant v) { this.transactionTo = v; }
}
