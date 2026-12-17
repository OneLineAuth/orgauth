package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 可选资源归属索引。 */
@Mapper
public interface ResourceOwnershipMapper {

    @Select("""
            SELECT org_id, owner_party_id
            FROM orgauth_authz.resource_ownership
            WHERE tenant_id = #{tenantId} AND resource_type = #{type} AND resource_id = #{id}
            """)
    Map<String, Object> find(@Param("tenantId") String tenantId,
                             @Param("type") String type,
                             @Param("id") String id);

    @Select("""
            SELECT tenant_id, resource_type, resource_id, org_id, owner_party_id,
                   version_no, updated_by, updated_at
            FROM orgauth_authz.resource_ownership
            WHERE tenant_id = #{tenantId}
            ORDER BY updated_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> list(@Param("tenantId") String tenantId, @Param("limit") int limit);

    @Insert("""
            INSERT INTO orgauth_authz.resource_ownership
                (tenant_id, resource_type, resource_id, org_id, owner_party_id,
                 version_no, updated_by, updated_at)
            VALUES
                (#{tenantId}, #{type}, #{id}, #{orgId}, #{ownerPartyId},
                 1, #{operator}, #{now})
            ON CONFLICT (tenant_id, resource_type, resource_id)
            DO UPDATE SET org_id = EXCLUDED.org_id,
                          owner_party_id = EXCLUDED.owner_party_id,
                          version_no = orgauth_authz.resource_ownership.version_no + 1,
                          updated_by = EXCLUDED.updated_by,
                          updated_at = EXCLUDED.updated_at
            """)
    int upsert(@Param("tenantId") String tenantId,
               @Param("type") String type,
               @Param("id") String id,
               @Param("orgId") String orgId,
               @Param("ownerPartyId") String ownerPartyId,
               @Param("operator") String operator,
               @Param("now") Instant now);
}
