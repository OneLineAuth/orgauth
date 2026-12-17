package com.orgauth.core.party.domain;

import java.time.Instant;

/**
 * 人员（party）领域实体 —— 骨架占位。
 *
 * <p>注意 party 是**非时态表**（冻结包 D-3 的决策）：改名不留历史版本，靠 audit_log 追溯。
 * 因此它不继承 TemporalEntity。这也说明：不是所有实体都该做双时态 ——
 * 时态化的代价是表数量与查询复杂度翻倍，只有"历史报表必须按当时口径出"的对象才值得。
 *
 * <p>TODO：字段按冻结包 §3.2 与架构文档 §4.1 补齐（party_type / 敏感证件加密列等）。
 */
public class Party {

    private String partyId;
    private String tenantId;
    private String partyCode;
    private String name;
    /** PERSON / EXTERNAL */
    private String partyType;
    private Instant updatedAt;

    public String getPartyId() {
        return partyId;
    }

    public void setPartyId(String partyId) {
        this.partyId = partyId;
    }

    public String getTenantId() {
        return tenantId;
    }

    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    public String getPartyCode() {
        return partyCode;
    }

    public void setPartyCode(String partyCode) {
        this.partyCode = partyCode;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPartyType() {
        return partyType;
    }

    public void setPartyType(String partyType) {
        this.partyType = partyType;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
