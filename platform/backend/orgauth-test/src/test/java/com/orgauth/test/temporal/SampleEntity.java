package com.orgauth.test.temporal;

import com.orgauth.common.temporal.TemporalEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 测试用最小实体：只保留"跨版本不可变列 + 业务可变列"三种典型字段。
 *
 * <p>为什么不直接用 OrgUnit：内核测试不应该依赖某个业务域（否则 order 变了测试全挂），
 * 也不应该为了让测试通过去改生产实体。这里用最小实体验证"内核契约"，
 * 各域自己的实体在各自模块里测。
 */
final class SampleEntity extends TemporalEntity {

    private String orgCode;
    private String orgName;
    private String lifecycleStatus = "NORMAL";

    private SampleEntity() {
    }

    static SampleEntity create(String id, String orgCode, String orgName) {
        SampleEntity entity = new SampleEntity();
        entity.setId(id);
        entity.setTenantId("T001");
        entity.orgCode = orgCode;
        entity.orgName = orgName;
        return entity;
    }

    /** 模拟"业务修改"：返回副本，不原地改（与生产实体的 newVersionWith 同构）。 */
    SampleEntity withName(String newName) {
        SampleEntity copy = new SampleEntity();
        copy.setId(getId());
        copy.setTenantId(getTenantId());
        copy.setVersionNo(getVersionNo());
        copy.setCreatedBy(getCreatedBy());
        copy.orgCode = this.orgCode;
        copy.orgName = newName;
        copy.lifecycleStatus = this.lifecycleStatus;
        return copy;
    }

    @Override
    public Map<String, Object> columnSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(super.columnSnapshot());
        snapshot.put("org_unit_id", getId());
        snapshot.put("org_code", orgCode);
        snapshot.put("org_name", orgName);
        snapshot.put("lifecycle_status", lifecycleStatus);
        return snapshot;
    }

    String getOrgCode() {
        return orgCode;
    }

    String getOrgName() {
        return orgName;
    }
}
