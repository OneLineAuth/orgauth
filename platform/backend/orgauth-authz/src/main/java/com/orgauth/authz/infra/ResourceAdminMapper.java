package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 资源目录（resource_type / permission）的读写。
 *
 * <p>动作名不入库：冻结的 {@code resource_type.action_list} 只有编码数组，动作中文名落在
 * 对应 {@code permission.permission_name} 上。这样"动作"与"权限"一一对应，
 * 不额外造表，也不会出现动作表与权限表各存一份名字、日后不一致。</p>
 *
 * <p>所有语句都显式带 {@code tenant_id}：认证 RLS 是兜底，不是唯一防线。</p>
 */
@Mapper
public interface ResourceAdminMapper {

    /** 租户内资源类型总数（分页用）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.resource_type
            WHERE tenant_id = #{tenantId}
            """)
    int countResources(@Param("tenantId") String tenantId);

    /**
     * 租户内资源类型分页列表。
     *
     * <p>{@code actionCount} 直接取 JSONB 数组长度；{@code permissionCount} 统计该资源下
     * 已生成的权限行数（含停用项，便于发现"动作删了但权限还在"的历史残留）。</p>
     */
    @Select("""
            SELECT rt.resource_code AS "resourceCode",
                   rt.resource_name AS "resourceName",
                   jsonb_array_length(rt.action_list) AS "actionCount",
                   (SELECT count(1)
                      FROM orgauth_authz.permission p
                     WHERE p.tenant_id = rt.tenant_id
                       AND p.resource_type_id = rt.resource_type_id) AS "permissionCount",
                   rt.is_active AS "isActive"
              FROM orgauth_authz.resource_type rt
             WHERE rt.tenant_id = #{tenantId}
             ORDER BY rt.resource_code
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<Map<String, Object>> selectResourcePage(@Param("tenantId") String tenantId,
                                                 @Param("offset") int offset,
                                                 @Param("limit") int limit);

    /** 资源编码是否已存在（含已停用的行：唯一约束是永久的，编码不能回收复用）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.resource_type
            WHERE tenant_id = #{tenantId} AND resource_code = #{resourceCode}
            """)
    int countResourceByCode(@Param("tenantId") String tenantId,
                            @Param("resourceCode") String resourceCode);

    /** 按编码取资源状态；停用资源同样返回（用于幂等判断）。 */
    @Select("""
            SELECT resource_type_id AS "resourceTypeId",
                   resource_code AS "resourceCode",
                   resource_name AS "resourceName",
                   action_list::text AS "actionList",
                   is_active AS "isActive"
              FROM orgauth_authz.resource_type
             WHERE tenant_id = #{tenantId} AND resource_code = #{resourceCode}
            """)
    Map<String, Object> selectResourceByCode(@Param("tenantId") String tenantId,
                                             @Param("resourceCode") String resourceCode);

    /**
     * 某资源的动作清单（只读）。
     *
     * <p>动作编码来自 {@code action_list}，动作中文名与权限码来自同事务生成的
     * {@code permission} 行；历史脏数据缺权限行时仍返回动作，{@code enabled=false}
     * 让控制台能看出「动作存在但权限行缺失」。</p>
     */
    @Select("""
            SELECT a.action_code AS "actionCode",
                   p.permission_name AS "actionName",
                   COALESCE(p.permission_code,
                            rt.resource_code || ':' || a.action_code) AS "permissionCode",
                   COALESCE(p.is_active, FALSE) AS "enabled"
              FROM orgauth_authz.resource_type rt
              CROSS JOIN LATERAL jsonb_array_elements_text(rt.action_list)
                   WITH ORDINALITY AS a(action_code, ord)
              LEFT JOIN orgauth_authz.permission p
                ON p.tenant_id = rt.tenant_id
               AND p.resource_type_id = rt.resource_type_id
               AND p.permission_code = rt.resource_code || ':' || a.action_code
             WHERE rt.tenant_id = #{tenantId}
               AND rt.resource_code = #{resourceCode}
             ORDER BY a.ord
            """)
    List<Map<String, Object>> selectResourceActions(@Param("tenantId") String tenantId,
                                                    @Param("resourceCode") String resourceCode);

    /**
     * 某动作（权限码，形如 {@code resource_code:action_code}）是否确实属于指定资源。
     *
     * <p>动作与权限一一对应，因此直接查 {@code permission} 并限定同一
     * {@code resource_type_id}；停用的权限行仍算"属于该资源"（历史规则可以保留）。</p>
     */
    @Select("""
            SELECT count(1)
              FROM orgauth_authz.permission p
              JOIN orgauth_authz.resource_type rt
                ON rt.resource_type_id = p.resource_type_id
               AND rt.tenant_id = p.tenant_id
             WHERE p.tenant_id = #{tenantId}
               AND rt.resource_code = #{resourceCode}
               AND p.permission_code = #{permissionCode}
            """)
    int countActionInResource(@Param("tenantId") String tenantId,
                              @Param("resourceCode") String resourceCode,
                              @Param("permissionCode") String permissionCode);

    @Insert("""
            INSERT INTO orgauth_authz.resource_type
                (resource_type_id, tenant_id, resource_code, resource_name, action_list,
                 is_active, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{resourceCode}, #{resourceName},
                 CAST(#{actionListJson} AS jsonb),
                 TRUE, #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertResourceType(@Param("id") String id,
                           @Param("tenantId") String tenantId,
                           @Param("resourceCode") String resourceCode,
                           @Param("resourceName") String resourceName,
                           @Param("actionListJson") String actionListJson,
                           @Param("actorId") String actorId,
                           @Param("now") Instant now);

    /** 追加动作：整列覆盖为"旧动作 + 新动作"的并集。 */
    @Update("""
            UPDATE orgauth_authz.resource_type
               SET action_list = CAST(#{actionListJson} AS jsonb),
                   updated_by = #{actorId},
                   updated_at = #{now}
             WHERE tenant_id = #{tenantId}
               AND resource_type_id = #{resourceTypeId}
               AND is_active
            """)
    int updateActionList(@Param("tenantId") String tenantId,
                         @Param("resourceTypeId") String resourceTypeId,
                         @Param("actionListJson") String actionListJson,
                         @Param("actorId") String actorId,
                         @Param("now") Instant now);

    /** 权限编码是否已存在（用于把唯一约束冲突提前翻译成 409）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.permission
            WHERE tenant_id = #{tenantId} AND permission_code = #{permissionCode}
            """)
    int countPermissionByCode(@Param("tenantId") String tenantId,
                              @Param("permissionCode") String permissionCode);

    @Insert("""
            INSERT INTO orgauth_authz.permission
                (permission_id, tenant_id, resource_type_id, permission_code, permission_name,
                 is_active, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{resourceTypeId}, #{permissionCode}, #{permissionName},
                 TRUE, #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertPermission(@Param("id") String id,
                         @Param("tenantId") String tenantId,
                         @Param("resourceTypeId") String resourceTypeId,
                         @Param("permissionCode") String permissionCode,
                         @Param("permissionName") String permissionName,
                         @Param("actorId") String actorId,
                         @Param("now") Instant now);

    /**
     * 引用数：该资源下仍处于生效态（双时态两列均未闭合）的 role_permission 行数。
     *
     * <p>与角色停用采用同一"热行"口径：任一列闭合即视为已回收，不再阻断。</p>
     */
    @Select("""
            SELECT count(1)
              FROM orgauth_authz.role_permission rp
              JOIN orgauth_authz.permission p
                ON p.permission_id = rp.permission_id AND p.tenant_id = rp.tenant_id
             WHERE rp.tenant_id = #{tenantId}
               AND p.resource_type_id = #{resourceTypeId}
               AND rp.transaction_to = 'infinity'::timestamptz
               AND rp.valid_to = 'infinity'::timestamptz
            """)
    int countActiveRolePermissions(@Param("tenantId") String tenantId,
                                   @Param("resourceTypeId") String resourceTypeId);

    /** 软删：{@code is_active = FALSE}，不物理删除；{@code AND is_active} 供并发幂等判断。 */
    @Update("""
            UPDATE orgauth_authz.resource_type
               SET is_active = FALSE,
                   updated_by = #{actorId},
                   updated_at = #{now}
             WHERE tenant_id = #{tenantId}
               AND resource_type_id = #{resourceTypeId}
               AND is_active
            """)
    int disableResource(@Param("tenantId") String tenantId,
                        @Param("resourceTypeId") String resourceTypeId,
                        @Param("actorId") String actorId,
                        @Param("now") Instant now);
}
