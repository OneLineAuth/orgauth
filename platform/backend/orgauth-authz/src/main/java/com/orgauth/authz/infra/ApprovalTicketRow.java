package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * {@code orgauth_authz.approval_ticket} 的判定侧/审批侧投影（审批闸门 / 3b）。
 *
 * <p>{@code paramDigest} 参与"批的是这件事"的判定；{@code grantRoleId} 是建单时固化的角色
 * （契约 §5.3.6：批准时直接用，不重算）。</p>
 */
public class ApprovalTicketRow {

    private String ticketId;
    private String tenantId;
    private String requestFingerprint;
    private String paramDigest;
    private String subjectPartyId;
    private String agentId;
    private String onBehalfOf;
    private String actionCode;
    private String resourceType;
    private String resourceId;
    private String orgId;
    private String riskLevel;
    private String status;
    private Instant requestedAt;
    private Instant expiresAt;
    private Instant decidedAt;
    private String grantRoleId;
    private String grantRoleAssignmentId;

    public String getTicketId() { return ticketId; }
    public void setTicketId(String v) { this.ticketId = v; }

    public String getTenantId() { return tenantId; }
    public void setTenantId(String v) { this.tenantId = v; }

    public String getRequestFingerprint() { return requestFingerprint; }
    public void setRequestFingerprint(String v) { this.requestFingerprint = v; }

    public String getParamDigest() { return paramDigest; }
    public void setParamDigest(String v) { this.paramDigest = v; }

    public String getSubjectPartyId() { return subjectPartyId; }
    public void setSubjectPartyId(String v) { this.subjectPartyId = v; }

    public String getAgentId() { return agentId; }
    public void setAgentId(String v) { this.agentId = v; }

    public String getOnBehalfOf() { return onBehalfOf; }
    public void setOnBehalfOf(String v) { this.onBehalfOf = v; }

    public String getActionCode() { return actionCode; }
    public void setActionCode(String v) { this.actionCode = v; }

    public String getResourceType() { return resourceType; }
    public void setResourceType(String v) { this.resourceType = v; }

    public String getResourceId() { return resourceId; }
    public void setResourceId(String v) { this.resourceId = v; }

    public String getOrgId() { return orgId; }
    public void setOrgId(String v) { this.orgId = v; }

    public String getRiskLevel() { return riskLevel; }
    public void setRiskLevel(String v) { this.riskLevel = v; }

    public String getStatus() { return status; }
    public void setStatus(String v) { this.status = v; }

    public Instant getRequestedAt() { return requestedAt; }
    public void setRequestedAt(Instant v) { this.requestedAt = v; }

    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant v) { this.expiresAt = v; }

    public Instant getDecidedAt() { return decidedAt; }
    public void setDecidedAt(Instant v) { this.decidedAt = v; }

    public String getGrantRoleId() { return grantRoleId; }
    public void setGrantRoleId(String v) { this.grantRoleId = v; }

    public String getGrantRoleAssignmentId() { return grantRoleAssignmentId; }
    public void setGrantRoleAssignmentId(String v) { this.grantRoleAssignmentId = v; }
}
