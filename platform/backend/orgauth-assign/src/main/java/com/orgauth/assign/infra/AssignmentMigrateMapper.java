package com.orgauth.assign.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 人员迁移需要的两个"不变式检查"查询。
 */
@Mapper
public interface AssignmentMigrateMapper {

    /**
     * 目标部门内该人员是否已有主任职（迁移后会出现两条主职 → 必须拦住）。
     *
     * <p>只看事务开口且业务有效的行：已闭合的历史主职不该阻断新的迁移。</p>
     */
    @Select("""
            SELECT count(1) FROM orgauth_assign.assignment
            WHERE tenant_id = #{tenantId}
              AND party_id = #{partyId}
              AND org_unit_id = #{orgUnitId}
              AND is_primary
              AND transaction_to = 'infinity'::timestamptz
              AND valid_to = 'infinity'::timestamptz
            """)
    int countPrimaryInOrg(@Param("tenantId") String tenantId,
                          @Param("partyId") String partyId,
                          @Param("orgUnitId") String orgUnitId);
}
