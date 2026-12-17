package com.orgauth.authz.infra;

import java.time.Instant;

/**
 * {@code authz_collection} 的行投影。
 *
 * <p>刻意不包含任何业务分类字段：表本身就没有 {@code type/kind/category}
 * （ADR-016 D1），投影里也就不可能出现——避免「字段长着长着就参与判定」。</p>
 */
public class CollectionRow {

    private String collectionId;
    private String collectionCode;
    private String collectionName;
    private int currentVersion;
    private int memberCount;
    private boolean active;
    private Instant createdAt;

    public String getCollectionId() {
        return collectionId;
    }

    public void setCollectionId(String collectionId) {
        this.collectionId = collectionId;
    }

    public String getCollectionCode() {
        return collectionCode;
    }

    public void setCollectionCode(String collectionCode) {
        this.collectionCode = collectionCode;
    }

    public String getCollectionName() {
        return collectionName;
    }

    public void setCollectionName(String collectionName) {
        this.collectionName = collectionName;
    }

    public int getCurrentVersion() {
        return currentVersion;
    }

    public void setCurrentVersion(int currentVersion) {
        this.currentVersion = currentVersion;
    }

    public int getMemberCount() {
        return memberCount;
    }

    public void setMemberCount(int memberCount) {
        this.memberCount = memberCount;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
