package com.orgauth.org.domain;

import com.orgauth.common.temporal.TemporalRepository;

/** 组织层级仓储接口：与 OrgUnitRepository 同构，只有时态语义的三种写操作。 */
public interface OrgHierarchyRepository extends TemporalRepository<OrgHierarchy> {
}
