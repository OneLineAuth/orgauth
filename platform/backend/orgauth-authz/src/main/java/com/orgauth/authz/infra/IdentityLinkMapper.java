package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Map;

/** 外部 IdP 用户 -> OrgAuth party 的映射。 */
@Mapper
public interface IdentityLinkMapper {

    @Select("""
            SELECT tenant_id, party_id, admin_role
            FROM orgauth_authz.identity_link
            WHERE issuer = #{issuer}
              AND external_username = #{username}
              AND is_active = TRUE
            LIMIT 1
            """)
    Map<String, Object> resolve(@Param("issuer") String issuer,
                                @Param("username") String username);
}
