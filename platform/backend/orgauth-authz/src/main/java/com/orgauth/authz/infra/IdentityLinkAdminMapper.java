package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** identity_link 管理 CRUD。 */
@Mapper
public interface IdentityLinkAdminMapper {

    @Select("""
            SELECT link_id, tenant_id, issuer, external_subject, external_username,
                   party_id, admin_role, is_active, created_at, updated_at
            FROM orgauth_authz.identity_link
            WHERE tenant_id = #{tenantId}
            ORDER BY is_active DESC, created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> list(@Param("tenantId") String tenantId, @Param("limit") int limit);

    @Select("""
            SELECT link_id, tenant_id, issuer, external_subject, external_username,
                   party_id, admin_role, is_active, created_at, updated_at
            FROM orgauth_authz.identity_link
            WHERE tenant_id = #{tenantId} AND link_id = #{linkId}
            """)
    Map<String, Object> find(@Param("tenantId") String tenantId, @Param("linkId") String linkId);

    @Insert("""
            INSERT INTO orgauth_authz.identity_link
                (link_id, tenant_id, issuer, external_subject, external_username,
                 party_id, admin_role, is_active, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{linkId}, #{tenantId}, #{issuer}, #{subject}, #{username},
                 #{partyId}, #{role}, #{active}, #{operator}, #{now}, #{operator}, #{now})
            """)
    int insert(@Param("linkId") String linkId,
               @Param("tenantId") String tenantId,
               @Param("issuer") String issuer,
               @Param("subject") String subject,
               @Param("username") String username,
               @Param("partyId") String partyId,
               @Param("role") String role,
               @Param("active") boolean active,
               @Param("operator") String operator,
               @Param("now") Instant now);

    @Update("""
            UPDATE orgauth_authz.identity_link
            SET party_id = #{partyId}, admin_role = #{role}, is_active = #{active},
                external_subject = #{subject}, updated_by = #{operator}, updated_at = #{now}
            WHERE tenant_id = #{tenantId} AND link_id = #{linkId}
            """)
    int update(@Param("tenantId") String tenantId,
               @Param("linkId") String linkId,
               @Param("partyId") String partyId,
               @Param("role") String role,
               @Param("active") boolean active,
               @Param("subject") String subject,
               @Param("operator") String operator,
               @Param("now") Instant now);
}
