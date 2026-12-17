package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 法人主体导入。 */
@Mapper
public interface LegalEntityImportMapper {

    @Select("""
            SELECT count(*) FROM orgauth_core.legal_entity
            WHERE tenant_id = #{tenantId} AND legal_name = #{name} AND is_active = TRUE
            """)
    int countByName(@Param("tenantId") String tenantId, @Param("name") String name);

    @Select("""
            SELECT count(*) FROM orgauth_core.legal_entity
            WHERE tenant_id = #{tenantId} AND tax_no = #{taxNo}
            """)
    int countByTaxNo(@Param("tenantId") String tenantId, @Param("taxNo") String taxNo);

    @Insert("""
            INSERT INTO orgauth_core.legal_entity
                (legal_entity_id, tenant_id, legal_name, tax_no, is_active,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{name}, #{taxNo}, TRUE,
                 #{operator}, #{now}, #{operator}, #{now})
            """)
    int insert(@Param("id") String id,
               @Param("tenantId") String tenantId,
               @Param("name") String name,
               @Param("taxNo") String taxNo,
               @Param("operator") String operator,
               @Param("now") Instant now);

    @Select("""
            SELECT legal_entity_id, legal_name, tax_no, is_active, created_at
            FROM orgauth_core.legal_entity
            WHERE tenant_id = #{tenantId}
            ORDER BY created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> list(@Param("tenantId") String tenantId, @Param("limit") int limit);

    @Select("""
            <script>
            SELECT count(*) FROM orgauth_org.org_unit
            WHERE tenant_id = #{tenantId} AND legal_entity_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int countOrgRefs(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);

    @Delete("""
            <script>
            DELETE FROM orgauth_core.legal_entity
            WHERE tenant_id = #{tenantId} AND legal_entity_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int deleteByIds(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);
}
