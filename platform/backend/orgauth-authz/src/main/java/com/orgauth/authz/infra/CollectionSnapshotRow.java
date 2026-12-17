package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * 一行为「即将写入的成员快照」。
 *
 * <p>{@code isolationUnitId} 必须在物化时从 {@code authz_org_isolation_snapshot}
 * 冗余写入：判定与展开只做一次索引条件，不递归组织树（ADR-016 D8）。
 * 空值在 DDL 层就会被 {@code ck_acms_isolation} 拒绝，这里不提供默认值。</p>
 */
public class CollectionSnapshotRow {

    private String tenantId;
    private String collectionId;
    private int collectionVersion;
    private String orgUnitId;
    /** EXPLICIT / RULE / BOTH（并集去重后仍标出来源）。 */
    private String sourceKind;
    private String ruleId;
    private String isolationUnitId;
    private Instant validFrom;
    private Instant builtAt;
    private String sourceMessageId;

    public String getTenantId() {
        return tenantId;
    }

    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    public String getCollectionId() {
        return collectionId;
    }

    public void setCollectionId(String collectionId) {
        this.collectionId = collectionId;
    }

    public int getCollectionVersion() {
        return collectionVersion;
    }

    public void setCollectionVersion(int collectionVersion) {
        this.collectionVersion = collectionVersion;
    }

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public String getSourceKind() {
        return sourceKind;
    }

    public void setSourceKind(String sourceKind) {
        this.sourceKind = sourceKind;
    }

    public String getRuleId() {
        return ruleId;
    }

    public void setRuleId(String ruleId) {
        this.ruleId = ruleId;
    }

    public String getIsolationUnitId() {
        return isolationUnitId;
    }

    public void setIsolationUnitId(String isolationUnitId) {
        this.isolationUnitId = isolationUnitId;
    }

    public Instant getValidFrom() {
        return validFrom;
    }

    public void setValidFrom(Instant validFrom) {
        this.validFrom = validFrom;
    }

    public Instant getBuiltAt() {
        return builtAt;
    }

    public void setBuiltAt(Instant builtAt) {
        this.builtAt = builtAt;
    }

    public String getSourceMessageId() {
        return sourceMessageId;
    }

    public void setSourceMessageId(String sourceMessageId) {
        this.sourceMessageId = sourceMessageId;
    }
}
