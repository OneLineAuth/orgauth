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
 * 授权维度定义的读写（{@code orgauth_authz.scope_dimension}）。
 *
 * <p><b>为什么单开 Mapper 而不改 {@link AuthzSessionMapper}</b>：后者是判定热路径上的
 * 只读数据源（契约 §3 的维度解析），本 Mapper 是控制台的管理面读写。混在一起会让
 * "解析只读"的边界变模糊，后续容易在解析 SQL 里顺手写状态。</p>
 *
 * <p><b>view_code 从哪来</b>：{@code scope_dimension} 只存 {@code view_id}，
 * 而接口对外用 {@code view_code}。按 TD-007 的边界，authz 读本域快照
 * {@code authz_org_view_snapshot}，不跨 schema JOIN {@code orgauth_org.org_view_definition}。
 * 快照缺行时 {@code view_code} 回 {@code null}，不伪造编码。</p>
 *
 * <p><b>所有语句都显式带 {@code tenant_id}</b>：认证/RLS 是兜底，不是唯一防线。</p>
 */
@Mapper
public interface ScopeDimensionAdminMapper {

    /** 租户内维度总数（含停用，分页用）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.scope_dimension
            WHERE tenant_id = #{tenantId}
            """)
    int countDimensions(@Param("tenantId") String tenantId);

    /**
     * 租户内维度分页列表。
     *
     * <p>不过滤 {@code is_active}：控制台必须看得到已停用维度，否则无法解释
     * "为什么这个维度不能再被指定"。{@code view_code} 取自本域视图快照。</p>
     */
    @Select("""
            SELECT sd.dimension_code AS "dimensionCode",
                   sd.dimension_name AS "dimensionName",
                   ovs.view_code     AS "viewCode",
                   sd.is_active      AS "isActive"
              FROM orgauth_authz.scope_dimension sd
              LEFT JOIN orgauth_authz.authz_org_view_snapshot ovs
                ON ovs.tenant_id = sd.tenant_id
               AND ovs.view_id = sd.view_id
             WHERE sd.tenant_id = #{tenantId}
             ORDER BY sd.dimension_code
             LIMIT #{limit} OFFSET #{offset}
            """)
    List<Map<String, Object>> selectDimensionPage(@Param("tenantId") String tenantId,
                                                  @Param("offset") int offset,
                                                  @Param("limit") int limit);

    /** 编码是否已被占用（含已停用行：唯一约束永久生效，编码不可回收复用）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.scope_dimension
            WHERE tenant_id = #{tenantId} AND dimension_code = #{dimensionCode}
            """)
    int countByCode(@Param("tenantId") String tenantId,
                    @Param("dimensionCode") String dimensionCode);

    /** 按编码取状态；停用行同样返回（用于幂等判断，而不是当成 404）。 */
    @Select("""
            SELECT dimension_id   AS "dimensionId",
                   dimension_code AS "dimensionCode",
                   dimension_name AS "dimensionName",
                   view_id        AS "viewId",
                   is_active      AS "isActive"
              FROM orgauth_authz.scope_dimension
             WHERE tenant_id = #{tenantId} AND dimension_code = #{dimensionCode}
            """)
    Map<String, Object> selectByCode(@Param("tenantId") String tenantId,
                                     @Param("dimensionCode") String dimensionCode);

    /**
     * 锁定当前启用维度集合，用于"停用唯一启用维度"的并发判定。
     *
     * <p>只统计不锁行无法阻止两个并发停用各自看到 N=2 后同时落库，把租户变成 0 维。
     * 这里对启用行加 {@code FOR UPDATE}，让停用操作串行化：后到的事务在锁释放后
     * 重新看到真实集合，再决定拒绝还是继续。</p>
     */
    @Select("""
            SELECT dimension_id   AS "dimensionId",
                   dimension_code AS "dimensionCode"
              FROM orgauth_authz.scope_dimension
             WHERE tenant_id = #{tenantId} AND is_active
             ORDER BY dimension_code
             FOR UPDATE
            """)
    List<Map<String, Object>> selectActiveForUpdate(@Param("tenantId") String tenantId);

    /**
     * 按 view_code 取启用视图的 view_id。
     *
     * <p>不区分大小写地"猜"编码会让同一视图出现两种写法；这里精确匹配。
     * 返回 {@code null} 表示该租户下视图不存在或已停用，调用方按 400 拒绝。</p>
     */
    @Select("""
            SELECT view_id
              FROM orgauth_authz.authz_org_view_snapshot
             WHERE tenant_id = #{tenantId}
               AND view_code = #{viewCode}
               AND is_active
             ORDER BY view_id
             LIMIT 1
            """)
    String selectActiveViewId(@Param("tenantId") String tenantId,
                              @Param("viewCode") String viewCode);

    @Insert("""
            INSERT INTO orgauth_authz.scope_dimension
                (dimension_id, tenant_id, dimension_code, dimension_name, view_id,
                 is_active, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{dimensionCode}, #{dimensionName},
                 #{viewId}, TRUE, #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertDimension(@Param("id") String id,
                        @Param("tenantId") String tenantId,
                        @Param("dimensionCode") String dimensionCode,
                        @Param("dimensionName") String dimensionName,
                        @Param("viewId") String viewId,
                        @Param("actorId") String actorId,
                        @Param("now") Instant now);

    /**
     * 软删：{@code is_active = FALSE}，不物理删除。
     *
     * <p>{@code AND is_active} 让并发停用中后到的一方影响行数为 0，调用方据此按
     * 幂等成功返回，而不是覆盖 {@code updated_by/updated_at} 制造伪变更。</p>
     */
    @Update("""
            UPDATE orgauth_authz.scope_dimension
               SET is_active = FALSE,
                   updated_by = #{actorId},
                   updated_at = #{now}
             WHERE tenant_id = #{tenantId}
               AND dimension_id = #{dimensionId}
               AND is_active
            """)
    int disableDimension(@Param("tenantId") String tenantId,
                         @Param("dimensionId") String dimensionId,
                         @Param("actorId") String actorId,
                         @Param("now") Instant now);
}
