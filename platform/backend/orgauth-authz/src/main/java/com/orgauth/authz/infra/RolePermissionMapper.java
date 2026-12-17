package com.orgauth.authz.infra;

import com.orgauth.authz.domain.RolePermission;
import com.orgauth.common.temporal.TemporalQuery;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

/**
 * {@code role_permission} 的时态 SQL（供 {@link RolePermissionRepositoryImpl} 使用）。
 *
 * <p>这里只出现仓储模板要求的三个动作：读一行 / CAS 闭合 / 插入新版本。
 * 业务代码不得直接调用本 Mapper 写时态行——写入入口只有
 * {@code RolePermissionRepository#insert}。</p>
 */
@Mapper
public interface RolePermissionMapper {

    /** 按双时态窗口读一行；场景选择与 {@code AssignmentMapper.selectOne} 保持一致。 */
    @Select("""
            <script>
            SELECT role_permission_id AS "id",
                   tenant_id          AS "tenantId",
                   role_id            AS "roleId",
                   permission_id      AS "permissionId",
                   record_status      AS "recordStatus",
                   version_no         AS "versionNo",
                   valid_from         AS "validFrom",
                   valid_to           AS "validTo",
                   transaction_from   AS "transactionFrom",
                   transaction_to     AS "transactionTo",
                   created_by         AS "createdBy",
                   created_at         AS "createdAt",
                   updated_by         AS "updatedBy",
                   updated_at         AS "updatedAt"
              FROM orgauth_authz.role_permission
             WHERE tenant_id = #{tenantId}
               AND role_permission_id = #{entityId}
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
    RolePermission selectOne(@Param("tenantId") String tenantId,
                             @Param("entityId") String entityId,
                             @Param("query") TemporalQuery query);

    @Insert("""
            INSERT INTO orgauth_authz.role_permission
                (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
                 valid_from, valid_to, transaction_from, transaction_to,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{roleId}, #{permissionId}, #{recordStatus}, #{versionNo},
                 #{validFrom}, #{validTo}, #{transactionFrom}, #{transactionTo},
                 #{createdBy}, #{createdAt}, #{updatedBy}, #{updatedAt})
            """)
    int insertVersion(RolePermission row);

    /** CAS 闭合当前热行：只改闭合列，且带 version_no 与 transaction_to 双重条件。 */
    @Update("""
            UPDATE orgauth_authz.role_permission
               SET valid_to       = #{closingValidTo},
                   transaction_to = #{transactionNow},
                   record_status  = 'SUPERSEDED',
                   updated_by     = #{actorId},
                   updated_at     = #{transactionNow}
             WHERE tenant_id = #{tenantId}
               AND role_permission_id = #{entityId}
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
