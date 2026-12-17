package com.orgauth.authz.infra;

import java.time.Instant;

/** {@code orgauth_authz.tool_execution} 行投影（四步编排，契约 §9.1）。 */
public class ToolExecutionRow {

    public static final String RESERVED = "RESERVED";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";

    private String tenantId;
    private String requestId;
    private String toolName;
    private String actionCode;
    private String principal;
    private String status;
    private String approvalTicketId;
    private Long quotaUsedAfter;
    private String resultJson;
    private boolean resultOmitted;
    private String errorDigest;
    private Instant createdAt;
    private Instant updatedAt;

    public String getTenantId() { return tenantId; }
    public void setTenantId(String v) { this.tenantId = v; }

    public String getRequestId() { return requestId; }
    public void setRequestId(String v) { this.requestId = v; }

    public String getToolName() { return toolName; }
    public void setToolName(String v) { this.toolName = v; }

    public String getActionCode() { return actionCode; }
    public void setActionCode(String v) { this.actionCode = v; }

    public String getPrincipal() { return principal; }
    public void setPrincipal(String v) { this.principal = v; }

    public String getStatus() { return status; }
    public void setStatus(String v) { this.status = v; }

    public String getApprovalTicketId() { return approvalTicketId; }
    public void setApprovalTicketId(String v) { this.approvalTicketId = v; }

    public Long getQuotaUsedAfter() { return quotaUsedAfter; }
    public void setQuotaUsedAfter(Long v) { this.quotaUsedAfter = v; }

    public String getResultJson() { return resultJson; }
    public void setResultJson(String v) { this.resultJson = v; }

    public boolean isResultOmitted() { return resultOmitted; }
    public void setResultOmitted(boolean v) { this.resultOmitted = v; }

    public String getErrorDigest() { return errorDigest; }
    public void setErrorDigest(String v) { this.errorDigest = v; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant v) { this.createdAt = v; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant v) { this.updatedAt = v; }
}
