package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 岗位导入。 */
@Mapper
public interface PositionImportMapper {

    @Select("""
            SELECT count(*) FROM orgauth_org.position
            WHERE tenant_id = #{tenantId} AND position_code = #{code}
              AND transaction_to = 'infinity'::timestamptz
            """)
    int countCurrentByCode(@Param("tenantId") String tenantId, @Param("code") String code);

    @Insert("""
            INSERT INTO orgauth_org.position
                (position_id, tenant_id, org_unit_id, position_code, position_name, job_family,
                 is_active, record_status, version_no, valid_from, valid_to,
                 transaction_from, transaction_to, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{orgUnitId}, #{code}, #{name}, #{jobFamily},
                 TRUE, 'ACTIVE', 1, #{now}, 'infinity'::timestamptz,
                 #{now}, 'infinity'::timestamptz, #{operator}, #{now}, #{operator}, #{now})
            """)
    int insert(@Param("id") String id,
               @Param("tenantId") String tenantId,
               @Param("orgUnitId") String orgUnitId,
               @Param("code") String code,
               @Param("name") String name,
               @Param("jobFamily") String jobFamily,
               @Param("operator") String operator,
               @Param("now") Instant now);

    @Select("""
            SELECT p.position_id, p.position_code, p.position_name, p.job_family,
                   p.is_active, o.org_code, o.org_name
            FROM orgauth_org.position p
            LEFT JOIN orgauth_org.org_unit o
              ON o.tenant_id = p.tenant_id AND o.org_unit_id = p.org_unit_id
            WHERE p.tenant_id = #{tenantId}
              AND p.transaction_to = 'infinity'::timestamptz
            ORDER BY p.created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> list(@Param("tenantId") String tenantId, @Param("limit") int limit);

    @Select("""
            <script>
            SELECT count(*) FROM orgauth_assign.assignment
            WHERE tenant_id = #{tenantId} AND position_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int countAssignmentRefs(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);

    @Delete("""
            <script>
            DELETE FROM orgauth_org.position
            WHERE tenant_id = #{tenantId} AND position_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int deleteByIds(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);
}
