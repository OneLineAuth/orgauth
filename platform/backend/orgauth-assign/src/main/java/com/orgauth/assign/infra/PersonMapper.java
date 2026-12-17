package com.orgauth.assign.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;

/**
 * 人员档案（party）+ 当前主职的读模型。
 *
 * <p>party 是 core 的非时态表；assignment 是 assign 的时态表。
 * 这里用只读 LATERAL JOIN 给列表补“当前主职”，不改变两个域各自的写边界。</p>
 *
 * <p><b>主部门名称</b>：按 <b>ADR-013 R13</b> 只读 {@code orgauth_org.org_unit} 当前行，
 * 仅用于管理侧展示（人员列表/详情）。前端不再用“当前视图组织树”反查名称，
 * 否则切到其它/空视图会回落显示组织编码。</p>
 */
@Mapper
public interface PersonMapper {

    /**
     * 人员分页（服务端分页）：只取当前页，不再把全表拉给前端。
     *
     * <p>5000 人规模下无分页的列表接口会拖垮浏览器，所以这里必须带
     * {@code LIMIT/OFFSET}；总数由 {@link #count} 单独统计（同一 keyword 条件）。</p>
     */
    @Select("""
            SELECT p.party_id              AS "partyId",
                   p.party_code            AS "partyCode",
                   p.name                  AS "name",
                   p.is_active             AS "active",
                   a.assignment_id         AS "primaryAssignmentId",
                   a.org_unit_id           AS "primaryOrgUnitId",
                   ou.org_name             AS "primaryOrgUnitName",
                   a.assignment_type       AS "primaryAssignmentType",
                   a.position_id           AS "primaryPositionId",
                   pos.position_name       AS "primaryPositionName",
                   -- 当前有效任职数：valid 窗口覆盖 now、未闭合、状态 ACTIVE。
                   -- 不能只按 transaction_to='infinity' 数：已结束但未闭合的旧任职会混进来
                   -- （实测刘丽 1 条有效被显示成 3，列名“岗位数”更加剧误解）。
                   (SELECT count(*) FROM orgauth_assign.assignment c
                     WHERE c.tenant_id = p.tenant_id AND c.party_id = p.party_id
                       AND c.transaction_to = 'infinity'::timestamptz
                       AND c.record_status = 'ACTIVE'
                       AND c.valid_from <= now()
                       AND c.valid_to > now()) AS "activeAssignmentCount",
                   -- 全部已开始的任职条数（含已结束，按 assignment 去重）：只用于任职历史文案。
                   (SELECT count(DISTINCT c.assignment_id) FROM orgauth_assign.assignment c
                     WHERE c.tenant_id = p.tenant_id AND c.party_id = p.party_id
                       AND c.valid_from <= now()) AS "assignmentHistoryCount"
            FROM orgauth_core.party p
            LEFT JOIN LATERAL (
                SELECT x.assignment_id, x.org_unit_id, x.assignment_type, x.position_id
                FROM orgauth_assign.assignment x
                WHERE x.tenant_id = p.tenant_id AND x.party_id = p.party_id
                  AND x.is_primary = TRUE
                  AND x.transaction_to = 'infinity'::timestamptz
                  AND x.record_status = 'ACTIVE'
                  -- 必须同时看 valid 轴：历史任职的 transaction_to 可能仍是 infinity（seed 补录），
                  -- 只按热行取会把"已结束的旧主职"当成当前主职。
                  AND x.valid_from <= now()
                  AND x.valid_to > now()
                ORDER BY x.valid_from DESC, x.version_no DESC
                LIMIT 1
            ) a ON TRUE
            LEFT JOIN orgauth_org.position pos
              ON pos.tenant_id = p.tenant_id
             AND pos.position_id = a.position_id
             AND pos.transaction_to = 'infinity'::timestamptz
            -- ADR-013 R13（已登记：assign → orgauth_org.org_unit 只读，仅人员列表/详情展示主部门名称）
            -- 显式带 tenant_id、只取当前认知行；禁入判定路径（/check 在 authz 本域快照）。
            LEFT JOIN orgauth_org.org_unit ou
              ON ou.tenant_id = p.tenant_id
             AND ou.org_unit_id = a.org_unit_id
             AND ou.valid_to = 'infinity'::timestamptz
             AND ou.transaction_to = 'infinity'::timestamptz
            WHERE p.tenant_id = #{tenantId}
              AND (#{keyword} = ''
                   OR p.name ILIKE '%' || #{keyword} || '%'
                   OR p.party_code ILIKE '%' || #{keyword} || '%')
            ORDER BY p.is_active DESC, p.name
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<PersonRow> listPage(@Param("tenantId") String tenantId,
                            @Param("keyword") String keyword,
                            @Param("limit") int limit,
                            @Param("offset") long offset);

    /** 与 {@link #listPage} 完全相同的过滤条件，只算总数（分页器要用）。 */
    @Select("""
            SELECT count(*) FROM orgauth_core.party p
            WHERE p.tenant_id = #{tenantId}
              AND (#{keyword} = ''
                   OR p.name ILIKE '%' || #{keyword} || '%'
                   OR p.party_code ILIKE '%' || #{keyword} || '%')
            """)
    long count(@Param("tenantId") String tenantId, @Param("keyword") String keyword);

    /**
     * 时点人员分页总数（只统计"该时点存在有效任职"的人）。
     *
     * <p><b>为什么不能只过滤 party</b>：party 是 core 的非时态表，一个人 2021 年根本
     * 还没入职，但 party 行今天仍存在。历史时点必须由 assignment 的有效窗口回答
     * "这个人当时在不在"，否则人员列表与组织树会出现两套答案（2026-11-19 虚机实测：
     * as_of=2021-01-01 树为 0 节点、人员列表却是 14 人）。</p>
     *
     * <p>三场景与 org-tree 一致：不传 → 走原有 {@link #count}（行为完全不变）；
     * 只传 as_of → valid 窗口 + 事务热行；再传 as_known_at → 事务轴按认识时点切片。</p>
     */
    @Select("""
            <script>
            SELECT count(*) FROM orgauth_core.party p
            WHERE p.tenant_id = #{tenantId}
              AND EXISTS (
                  SELECT 1 FROM orgauth_assign.assignment e
                  WHERE e.tenant_id = p.tenant_id
                    AND e.party_id = p.party_id
                    AND e.record_status = 'ACTIVE'
                    AND e.valid_from &lt;= #{asOf}
                    AND e.valid_to &gt; #{asOf}
                    <choose>
                        <when test="asKnownAt != null">
                            AND e.transaction_from &lt;= #{asKnownAt}
                            AND e.transaction_to &gt; #{asKnownAt}
                        </when>
                        <otherwise>
                            AND e.transaction_to = 'infinity'::timestamptz
                        </otherwise>
                    </choose>
              )
              AND (#{keyword} = ''
                   OR p.name ILIKE '%' || #{keyword} || '%'
                   OR p.party_code ILIKE '%' || #{keyword} || '%')
            </script>
            """)
    long countAsOf(@Param("tenantId") String tenantId,
                   @Param("keyword") String keyword,
                   @Param("asOf") Instant asOf,
                   @Param("asKnownAt") Instant asKnownAt);

    /**
     * 时点人员分页列表：主职列与计数列都按 {@code asOf} 求值，避免"人按历史时点筛出来了，
     * 主部门却显示今天/未来的任职"。
     *
     * <p>排序与分页条件与 {@link #listPage} 保持一致，存量调用不经过这里。</p>
     */
    @Select("""
            <script>
            SELECT p.party_id              AS "partyId",
                   p.party_code            AS "partyCode",
                   p.name                  AS "name",
                   p.is_active             AS "active",
                   a.assignment_id         AS "primaryAssignmentId",
                   a.org_unit_id           AS "primaryOrgUnitId",
                   ou.org_name             AS "primaryOrgUnitName",
                   a.assignment_type       AS "primaryAssignmentType",
                   a.position_id           AS "primaryPositionId",
                   pos.position_name       AS "primaryPositionName",
                   (SELECT count(*) FROM orgauth_assign.assignment c
                     WHERE c.tenant_id = p.tenant_id AND c.party_id = p.party_id
                       AND c.record_status = 'ACTIVE'
                       <choose>
                           <when test="asKnownAt != null">
                               AND c.transaction_from &lt;= #{asKnownAt}
                               AND c.transaction_to &gt; #{asKnownAt}
                           </when>
                           <otherwise>
                               AND c.transaction_to = 'infinity'::timestamptz
                           </otherwise>
                       </choose>
                       AND c.valid_from &lt;= #{asOf}
                       AND c.valid_to &gt; #{asOf}) AS "activeAssignmentCount",
                   (SELECT count(DISTINCT c.assignment_id) FROM orgauth_assign.assignment c
                     WHERE c.tenant_id = p.tenant_id AND c.party_id = p.party_id
                       AND c.valid_from &lt;= #{asOf}) AS "assignmentHistoryCount"
            FROM orgauth_core.party p
            LEFT JOIN LATERAL (
                SELECT x.assignment_id, x.org_unit_id, x.assignment_type, x.position_id
                FROM orgauth_assign.assignment x
                WHERE x.tenant_id = p.tenant_id AND x.party_id = p.party_id
                  AND x.is_primary = TRUE
                  AND x.record_status = 'ACTIVE'
                  AND x.valid_from &lt;= #{asOf}
                  AND x.valid_to &gt; #{asOf}
                  <choose>
                      <when test="asKnownAt != null">
                          AND x.transaction_from &lt;= #{asKnownAt}
                          AND x.transaction_to &gt; #{asKnownAt}
                      </when>
                      <otherwise>
                          AND x.transaction_to = 'infinity'::timestamptz
                      </otherwise>
                  </choose>
                ORDER BY x.valid_from DESC, x.version_no DESC
                LIMIT 1
            ) a ON TRUE
            LEFT JOIN orgauth_org.position pos
              ON pos.tenant_id = p.tenant_id
             AND pos.position_id = a.position_id
             AND pos.transaction_to = 'infinity'::timestamptz
            LEFT JOIN orgauth_org.org_unit ou
              ON ou.tenant_id = p.tenant_id
             AND ou.org_unit_id = a.org_unit_id
             AND ou.valid_to = 'infinity'::timestamptz
             AND ou.transaction_to = 'infinity'::timestamptz
            WHERE p.tenant_id = #{tenantId}
              AND EXISTS (
                  SELECT 1 FROM orgauth_assign.assignment e
                  WHERE e.tenant_id = p.tenant_id
                    AND e.party_id = p.party_id
                    AND e.record_status = 'ACTIVE'
                    AND e.valid_from &lt;= #{asOf}
                    AND e.valid_to &gt; #{asOf}
                    <choose>
                        <when test="asKnownAt != null">
                            AND e.transaction_from &lt;= #{asKnownAt}
                            AND e.transaction_to &gt; #{asKnownAt}
                        </when>
                        <otherwise>
                            AND e.transaction_to = 'infinity'::timestamptz
                        </otherwise>
                    </choose>
              )
              AND (#{keyword} = ''
                   OR p.name ILIKE '%' || #{keyword} || '%'
                   OR p.party_code ILIKE '%' || #{keyword} || '%')
            ORDER BY p.is_active DESC, p.name
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<PersonRow> listPageAsOf(@Param("tenantId") String tenantId,
                                 @Param("keyword") String keyword,
                                 @Param("asOf") Instant asOf,
                                 @Param("asKnownAt") Instant asKnownAt,
                                 @Param("limit") int limit,
                                 @Param("offset") long offset);

    /**
     * 全租户人员编号（只投影 party_code）。
     *
     * <p>给导入校验做"编号是否已存在"的集合用：整行列表在 5000 人下没必要，
     * 只取一列即可，也不受分页上限影响。</p>
     */
    @Select("""
            SELECT p.party_code FROM orgauth_core.party p
            WHERE p.tenant_id = #{tenantId}
            """)
    List<String> selectAllPartyCodes(@Param("tenantId") String tenantId);

    @Select("""
            SELECT p.party_id              AS "partyId",
                   p.party_code            AS "partyCode",
                   p.name                  AS "name",
                   p.is_active             AS "active",
                   a.assignment_id         AS "primaryAssignmentId",
                   a.org_unit_id           AS "primaryOrgUnitId",
                   ou.org_name             AS "primaryOrgUnitName",
                   a.assignment_type       AS "primaryAssignmentType",
                   a.position_id           AS "primaryPositionId",
                   pos.position_name       AS "primaryPositionName",
                   -- 当前有效任职数：valid 窗口覆盖 now、未闭合、状态 ACTIVE。
                   -- 不能只按 transaction_to='infinity' 数：已结束但未闭合的旧任职会混进来
                   -- （实测刘丽 1 条有效被显示成 3，列名“岗位数”更加剧误解）。
                   (SELECT count(*) FROM orgauth_assign.assignment c
                     WHERE c.tenant_id = p.tenant_id AND c.party_id = p.party_id
                       AND c.transaction_to = 'infinity'::timestamptz
                       AND c.record_status = 'ACTIVE'
                       AND c.valid_from <= now()
                       AND c.valid_to > now()) AS "activeAssignmentCount",
                   -- 全部已开始的任职条数（含已结束，按 assignment 去重）：只用于任职历史文案。
                   (SELECT count(DISTINCT c.assignment_id) FROM orgauth_assign.assignment c
                     WHERE c.tenant_id = p.tenant_id AND c.party_id = p.party_id
                       AND c.valid_from <= now()) AS "assignmentHistoryCount"
            FROM orgauth_core.party p
            LEFT JOIN LATERAL (
                SELECT x.assignment_id, x.org_unit_id, x.assignment_type, x.position_id
                FROM orgauth_assign.assignment x
                WHERE x.tenant_id = p.tenant_id AND x.party_id = p.party_id
                  AND x.is_primary = TRUE
                  AND x.transaction_to = 'infinity'::timestamptz
                  AND x.record_status = 'ACTIVE'
                  -- 必须同时看 valid 轴：历史任职的 transaction_to 可能仍是 infinity（seed 补录），
                  -- 只按热行取会把"已结束的旧主职"当成当前主职。
                  AND x.valid_from <= now()
                  AND x.valid_to > now()
                ORDER BY x.valid_from DESC, x.version_no DESC
                LIMIT 1
            ) a ON TRUE
            LEFT JOIN orgauth_org.position pos
              ON pos.tenant_id = p.tenant_id
             AND pos.position_id = a.position_id
             AND pos.transaction_to = 'infinity'::timestamptz
            -- ADR-013 R13（已登记：assign → orgauth_org.org_unit 只读，仅人员列表/详情展示主部门名称）
            -- 显式带 tenant_id、只取当前认知行；禁入判定路径（/check 在 authz 本域快照）。
            LEFT JOIN orgauth_org.org_unit ou
              ON ou.tenant_id = p.tenant_id
             AND ou.org_unit_id = a.org_unit_id
             AND ou.valid_to = 'infinity'::timestamptz
             AND ou.transaction_to = 'infinity'::timestamptz
            WHERE p.tenant_id = #{tenantId} AND p.party_id = #{partyId}
            """)
    PersonRow find(@Param("tenantId") String tenantId, @Param("partyId") String partyId);

    @Select("""
            SELECT count(*) FROM orgauth_core.party
            WHERE tenant_id = #{tenantId} AND party_code = #{partyCode}
            """)
    int countByCode(@Param("tenantId") String tenantId, @Param("partyCode") String partyCode);

    @Insert("""
            INSERT INTO orgauth_core.party
                (party_id, tenant_id, party_code, party_type, name, is_active,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{partyId}, #{tenantId}, #{partyCode}, 'PERSON', #{name}, TRUE,
                 #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertParty(@Param("partyId") String partyId,
                    @Param("tenantId") String tenantId,
                    @Param("partyCode") String partyCode,
                    @Param("name") String name,
                    @Param("actorId") String actorId,
                    @Param("now") Instant now);

    @Update("""
            UPDATE orgauth_core.party
            SET name = #{name}, updated_by = #{actorId}, updated_at = #{now}
            WHERE tenant_id = #{tenantId} AND party_id = #{partyId}
            """)
    int updateName(@Param("tenantId") String tenantId,
                   @Param("partyId") String partyId,
                   @Param("name") String name,
                   @Param("actorId") String actorId,
                   @Param("now") Instant now);

    @Update("""
            UPDATE orgauth_core.party
            SET is_active = FALSE, updated_by = #{actorId}, updated_at = #{now}
            WHERE tenant_id = #{tenantId} AND party_id = #{partyId}
            """)
    int deactivate(@Param("tenantId") String tenantId,
                   @Param("partyId") String partyId,
                   @Param("actorId") String actorId,
                   @Param("now") Instant now);

    @Select("""
            SELECT assignment_id FROM orgauth_assign.assignment
            WHERE tenant_id = #{tenantId} AND party_id = #{partyId}
              AND transaction_to = 'infinity'::timestamptz
              AND record_status = 'ACTIVE'
            """)
    List<String> activeAssignmentIds(@Param("tenantId") String tenantId,
                                     @Param("partyId") String partyId);

    /**
     * 某人在时点上生效的主职（调岗要闭合的那一条）。
     *
     * <p>用 {@code valid_from <= at AND valid_to > at} 而不是只看热行：未来生效的调岗
     * 会提前插入新任职，不能把它误当成"当前主职"再闭合一次。</p>
     */
    @Select("""
            SELECT assignment_id FROM orgauth_assign.assignment
            WHERE tenant_id = #{tenantId} AND party_id = #{partyId}
              AND is_primary = TRUE
              AND transaction_to = 'infinity'::timestamptz
              AND record_status = 'ACTIVE'
              AND valid_from <= #{asOf}
              AND valid_to > #{asOf}
            ORDER BY valid_from DESC
            LIMIT 1
            """)
    String findActivePrimaryAssignmentId(@Param("tenantId") String tenantId,
                                         @Param("partyId") String partyId,
                                         @Param("asOf") Instant asOf);
}
