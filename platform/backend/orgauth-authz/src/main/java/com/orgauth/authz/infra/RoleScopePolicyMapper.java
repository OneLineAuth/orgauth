package com.orgauth.authz.infra;

import com.orgauth.authz.domain.RoleScopePolicy;
import com.orgauth.common.temporal.TemporalQuery;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

/**
 * {@code role_scope_policy} 的时态 SQL（供 {@link RoleScopePolicyRepositoryImpl} 使用）。
 *
 * <p>与 {@code RolePermissionMapper} 同构；唯一差异是 {@code permission_id} 可空。
 * 空值映射依赖 {@code jdbc-type-for-null: NULL}（application.yml 已配置），
 * 否则 PG 驱动在批量绑定时会报 "无法推断参数类型"。</p>
 */
@Mapper
public interface RoleScopePolicyMapper {

    @Select("""
            <script>
            SELECT role_scope_policy_id AS "id",
                   tenant_id             AS "tenantId",
                   role_id               AS "roleId",
                   policy_id             AS "policyId",
                   permission_id         AS "permissionId",
                   record_status         AS "recordStatus",
                   version_no            AS "versionNo",
                   valid_from            AS "validFrom",
                   valid_to              AS "validTo",
                   transaction_from      AS "transactionFrom",
                   transaction_to        AS "transactionTo",
                   created_by            AS "createdBy",
                   created_at            AS "createdAt",
                   updated_by            AS "updatedBy",
                   updated_at            AS "updatedAt"
              FROM orgauth_authz.role_scope_policy
             WHERE tenant_id = #{tenantId}
               AND role_scope_policy_id = #{entityId}
            <choose>
                <when test="query.asKnownAt != null">
                   AND valid_from &lt;= #{query.asOf}
                   AND valid_to &gt; #{query.asOf}
                   AND transaction_from &lt;= #{query.asKnownAt}
                   AND transaction_to &gt; #{query.asKnownAt}
                </when>
                <when test="query.asOf != null">
                   AND valid_from &lt;= #{query.asOf}
                   AND valid_to &gt; #{query.asOf}
                   AND transaction_to = 'infinity'::timestamptz
                </when>
                <otherwise>
                   AND valid_from &lt;= #{query.now}
                   AND valid_to &gt; #{query.now}
                   AND transaction_to = 'infinity'::timestamptz
                </otherwise>
            </choose>
             ORDER BY version_no DESC
             LIMIT 1
            </script>
            """)
    RoleScopePolicy selectOne(@Param("tenantId") String tenantId,
                              @Param("entityId") String entityId,
                              @Param("query") TemporalQuery query);

    @Insert("""
            INSERT INTO orgauth_authz.role_scope_policy
                (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
                 record_status, version_no,
                 valid_from, valid_to, transaction_from, transaction_to,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{roleId}, #{policyId}, #{permissionId},
                 #{recordStatus}, #{versionNo},
                 #{validFrom}, #{validTo}, #{transactionFrom}, #{transactionTo},
                 #{createdBy}, #{createdAt}, #{updatedBy}, #{updatedAt})
            """)
    int insertVersion(RoleScopePolicy row);

    @Update("""
            UPDATE orgauth_authz.role_scope_policy
               SET valid_to       = #{closingValidTo},
                   transaction_to = #{transactionNow},
                   record_status  = 'SUPERSEDED',
                   updated_by     = #{actorId},
                   updated_at     = #{transactionNow}
             WHERE tenant_id = #{tenantId}
               AND role_scope_policy_id = #{entityId}
               AND version_no = #{expectedVersionNo}
               AND transaction_to = 'infinity'::timestamptz
            """)
    int casCloseCurrent(@Param("tenantId") String tenantId,
                        @Param("entityId") String entityId,
                        @Param("expectedVersionNo") int expectedVersionNo,
                        @Param("closingValidTo") Instant closingValidTo,
                        @Param("transactionNow") Instant transactionNow,
                        @Param("actorId") String actorId);
}
