package com.orgauth.authz.infra;

/**
 * 命中的穿透授权（ADR-015 D5 / R2）。
 *
 * <p>判定只需要授权 ID 与留痕字段：理由与批准人必须能在审计里回答
 * "谁在什么时候以什么理由穿透了哪个单元"，因此随判定一起带出。</p>
 */
public class PenetrationGrantRow {

    private String grantId;
    private String fromIsolationUnitId;
    private String targetIsolationUnitId;
    private String reason;
    private String approvedBy;

    public String getGrantId() {
        return grantId;
    }

    public void setGrantId(String grantId) {
        this.grantId = grantId;
    }

    public String getFromIsolationUnitId() {
        return fromIsolationUnitId;
    }

    public void setFromIsolationUnitId(String fromIsolationUnitId) {
        this.fromIsolationUnitId = fromIsolationUnitId;
    }

    public String getTargetIsolationUnitId() {
        return targetIsolationUnitId;
    }

    public void setTargetIsolationUnitId(String targetIsolationUnitId) {
        this.targetIsolationUnitId = targetIsolationUnitId;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getApprovedBy() {
        return approvedBy;
    }

    public void setApprovedBy(String approvedBy) {
        this.approvedBy = approvedBy;
    }
}
