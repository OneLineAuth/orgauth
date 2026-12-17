package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 岗位管理端读写（ADR-019 T4 / v1.6）。
 *
 * <p><b>边界</b>：本 mapper 只服务管理端（列表 / 影响预览 / 停用守卫），
 * 不进入 {@code /check} 判定路径。判定侧读岗位只走 authz 快照的
 * {@code authz_assignment_snapshot.position_id}（TD-007 / ADR-019 D6）。</p>
 *
 * <p><b>跨域只读登记</b>：</p>
 * <ul>
 *   <li>org → assign：在岗人数 / 空岗位人数（与现有 ChangePreviewMapper 同口径）；</li>
 *   <li>org → authz：{@code role_assignment} 热行计数（ADR-013 R3 扩行，仅用于停用守卫）。</li>
 * </ul>
 */
@Mapper
public interface PositionAdminMapper {

    /** 分页总数；keyword 匹配编码/名称，orgUnitId 过滤所属组织。 */
    @Select("""
            <script>
            SELECT count(1)
              FROM orgauth_org.position p
             WHERE p.tenant_id = #{tenantId}
               AND p.transaction_to = 'infinity'::timestamptz
            <if test="orgUnitId != null and orgUnitId != ''">
               AND p.org_unit_id = #{orgUnitId}
            </if>
            <if test="keyword != null and keyword != ''">
               AND (p.position_code ILIKE '%' || #{keyword} || '%'
                    OR p.position_name ILIKE '%' || #{keyword} || '%')
            </if>
            <if test="activeOnly">
               AND p.is_active
            </if>
            </script>
            """)
    long countPage(@Param("tenantId") String tenantId,
                   @Param("keyword") String keyword,
                   @Param("orgUnitId") String orgUnitId,
                   @Param("activeOnly") boolean activeOnly);

    /**
     * 岗位分页列表。
     *
     * <p>在岗人数直接由 assign 域当前任职计数得到，口径与影响预览一致：只算
     * 事务轴未闭合、业务轴在现在生效的 ACTIVE 行。空岗位的任职不会被计入任何岗位。</p>
     */
    @Select("""
            <script>
            SELECT p.position_id    AS "positionId",
                   p.position_code  AS "positionCode",
                   p.position_name  AS "positionName",
                   p.org_unit_id    AS "orgUnitId",
                   o.org_name       AS "orgUnitName",
                   p.job_family     AS "jobFamily",
                   p.is_active      AS "active",
                   (SELECT count(*)
                      FROM orgauth_assign.assignment a
                     WHERE a.tenant_id = p.tenant_id
                       AND a.position_id = p.position_id
                       AND a.record_status = 'ACTIVE'
                       AND a.transaction_to = 'infinity'::timestamptz
                       AND a.valid_from &lt;= now()
                       AND a.valid_to > now()) AS "inPostCount"
              FROM orgauth_org.position p
              LEFT JOIN orgauth_org.org_unit o
                ON o.tenant_id = p.tenant_id
               AND o.org_unit_id = p.org_unit_id
               AND o.transaction_to = 'infinity'::timestamptz
             WHERE p.tenant_id = #{tenantId}
               AND p.transaction_to = 'infinity'::timestamptz
            <if test="orgUnitId != null and orgUnitId != ''">
               AND p.org_unit_id = #{orgUnitId}
            </if>
            <if test="keyword != null and keyword != ''">
               AND (p.position_code ILIKE '%' || #{keyword} || '%'
                    OR p.position_name ILIKE '%' || #{keyword} || '%')
            </if>
            <if test="activeOnly">
               AND p.is_active
            </if>
             ORDER BY o.org_name NULLS LAST, p.position_code
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> selectPage(@Param("tenantId") String tenantId,
                                         @Param("keyword") String keyword,
                                         @Param("orgUnitId") String orgUnitId,
                                         @Param("activeOnly") boolean activeOnly,
                                         @Param("offset") int offset,
                                         @Param("limit") int limit);

    /** 当前认知行（管理端编辑/停用用）。 */
    @Select("""
            SELECT p.position_id    AS "positionId",
                   p.position_code  AS "positionCode",
                   p.position_name  AS "positionName",
                   p.org_unit_id    AS "orgUnitId",
                   p.job_family     AS "jobFamily",
                   p.is_active      AS "active",
                   p.version_no     AS "versionNo",
                   p.valid_from     AS "validFrom"
              FROM orgauth_org.position p
             WHERE p.tenant_id = #{tenantId}
               AND p.position_id = #{positionId}
               AND p.transaction_to = 'infinity'::timestamptz
             ORDER BY p.version_no DESC
             LIMIT 1
            """)
    Map<String, Object> selectCurrentById(@Param("tenantId") String tenantId,
                                          @Param("positionId") String positionId);

    /** 编码占用（含历史行）：U02 编码租户内唯一且永不复用。 */
    @Select("""
            SELECT count(1) FROM orgauth_org.position
             WHERE tenant_id = #{tenantId} AND position_code = #{positionCode}
            """)
    int countByCode(@Param("tenantId") String tenantId,
                    @Param("positionCode") String positionCode);

    /** 当前认知行按编码（用于 409 回显占用岗位）。 */
    @Select("""
            SELECT p.position_id AS "positionId", p.position_code AS "positionCode"
              FROM orgauth_org.position p
             WHERE p.tenant_id = #{tenantId}
               AND p.position_code = #{positionCode}
               AND p.transaction_to = 'infinity'::timestamptz
             LIMIT 1
            """)
    Map<String, Object> selectCurrentByCode(@Param("tenantId") String tenantId,
                                            @Param("positionCode") String positionCode);

    /** 所属组织必须存在且未撤销（岗位不能挂到已撤销组织）。 */
    @Select("""
            SELECT o.org_name AS "orgName", o.lifecycle_status AS "lifecycleStatus"
              FROM orgauth_org.org_unit o
             WHERE o.tenant_id = #{tenantId}
               AND o.org_unit_id = #{orgUnitId}
               AND o.transaction_to = 'infinity'::timestamptz
             LIMIT 1
            """)
    Map<String, Object> selectOrg(@Param("tenantId") String tenantId,
                                  @Param("orgUnitId") String orgUnitId);

    @Insert("""
            INSERT INTO orgauth_org.position
                (position_id, tenant_id, org_unit_id, position_code, position_name, job_family,
                 is_active, record_status, version_no,
                 valid_from, valid_to, transaction_from, transaction_to,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{positionId}, #{tenantId}, #{orgUnitId}, #{positionCode}, #{positionName}, #{jobFamily},
                 #{active}, 'ACTIVE', #{versionNo},
                 #{validFrom}, 'infinity'::timestamptz, #{now}, 'infinity'::timestamptz,
                 #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertVersion(@Param("positionId") String positionId,
                      @Param("tenantId") String tenantId,
                      @Param("orgUnitId") String orgUnitId,
                      @Param("positionCode") String positionCode,
                      @Param("positionName") String positionName,
                      @Param("jobFamily") String jobFamily,
                      @Param("active") boolean active,
                      @Param("versionNo") int versionNo,
                      @Param("validFrom") Instant validFrom,
                      @Param("now") Instant now,
                      @Param("actorId") String actorId);

    /** CAS 闭合当前热行：只允许闭合一次，返回 0 表示并发下已被他人闭合。 */
    @Update("""
            UPDATE orgauth_org.position
               SET valid_to       = #{closingValidTo},
                   transaction_to = #{now},
                   record_status  = 'SUPERSEDED',
                   updated_by     = #{actorId},
                   updated_at     = #{now}
             WHERE tenant_id = #{tenantId}
               AND position_id = #{positionId}
               AND version_no = #{versionNo}
               AND transaction_to = 'infinity'::timestamptz
            """)
    int casCloseCurrent(@Param("tenantId") String tenantId,
                        @Param("positionId") String positionId,
                        @Param("versionNo") int versionNo,
                        @Param("closingValidTo") Instant closingValidTo,
                        @Param("now") Instant now,
                        @Param("actorId") String actorId);

    /** 当前在岗任职数（停用阻断条件）。 */
    @Select("""
            SELECT count(1)
              FROM orgauth_assign.assignment a
             WHERE a.tenant_id = #{tenantId}
               AND a.position_id = #{positionId}
               AND a.record_status = 'ACTIVE'
               AND a.transaction_to = 'infinity'::timestamptz
               AND a.valid_from <= now()
               AND a.valid_to > now()
            """)
    long countActiveAssignments(@Param("tenantId") String tenantId,
                                @Param("positionId") String positionId);

    /**
     * 全租户「无岗位在岗任职」总数（ADR-019 / 验收 #14，只读）。
     *
     * <p>空岗位 = 无岗位授权来源：这些任职不会命中任何 POSITION 授权，也不继承组织
     * 或上级岗位。计数口径与在岗人数一致（认知轴当前行 + 业务轴当前生效）。</p>
     */
    @Select("""
            SELECT count(1)
              FROM orgauth_assign.assignment a
             WHERE a.tenant_id = #{tenantId}
               AND a.position_id IS NULL
               AND a.record_status = 'ACTIVE'
               AND a.transaction_to = 'infinity'::timestamptz
               AND a.valid_from <= now()
               AND a.valid_to > now()
            """)
    long countUnassignedCurrentAssignments(@Param("tenantId") String tenantId);

    /**
     * 「无岗位在岗任职」清单（只读）。
     *
     * <p>姓名走 {@code orgauth_core.party}（ADR-013 R1 共享平台读），组织名走 org 自有
     * 主数据；不跨读 authz，也不进入 {@code /check}。名称缺失时保留 null，由前端显示 ID，
     * 不伪造。</p>
     */
    @Select("""
            SELECT a.assignment_id AS "assignmentId",
                   a.party_id      AS "partyId",
                   p.name          AS "partyName",
                   a.org_unit_id   AS "orgUnitId",
                   o.org_name      AS "orgUnitName",
                   a.valid_from    AS "validFrom"
              FROM orgauth_assign.assignment a
              LEFT JOIN orgauth_core.party p
                ON p.tenant_id = a.tenant_id
               AND p.party_id = a.party_id
              LEFT JOIN orgauth_org.org_unit o
                ON o.tenant_id = a.tenant_id
               AND o.org_unit_id = a.org_unit_id
               AND o.transaction_to = 'infinity'::timestamptz
             WHERE a.tenant_id = #{tenantId}
               AND a.position_id IS NULL
               AND a.record_status = 'ACTIVE'
               AND a.transaction_to = 'infinity'::timestamptz
               AND a.valid_from <= now()
               AND a.valid_to > now()
             ORDER BY o.org_name NULLS LAST, p.party_code NULLS LAST, a.valid_from
            """)
    List<Map<String, Object>> selectUnassignedCurrentAssignments(@Param("tenantId") String tenantId);

    /**
     * 该岗位上的 POSITION 授权热行数（ADR-019 D9 第一道阻断）。
     *
     * <p>这是 org → authz 的只读计数，按 ADR-013 R3 扩行登记，只用于管理端停用守卫。</p>
     */
    @Select("""
            SELECT count(1)
              FROM orgauth_authz.role_assignment ra
             WHERE ra.tenant_id = #{tenantId}
               AND ra.carrier_type = 'POSITION'
               AND ra.carrier_id = #{positionId}
               AND ra.transaction_to = 'infinity'::timestamptz
               AND ra.valid_to = 'infinity'::timestamptz
            """)
    long countHotRoleAssignments(@Param("tenantId") String tenantId,
                                 @Param("positionId") String positionId);

    /**
     * 影响预览：一次查询返回三个数。
     *
     * <ul>
     *   <li>{@code inPostCount}：在该岗位上的当前任职人数（判定上可能命中岗位授权的人）；</li>
     *   <li>{@code crossUnitCount}：其中任职组织与岗位所属组织不在同一隔离单元的人数
     *       （岗位不产生穿透，这部分人即便命中授权也会被隔离闸门收紧）；</li>
     *   <li>{@code emptyPostCount}：同组织下 {@code position_id} 为空的当前任职人数
     *       （空岗位 = 无岗位授权来源，零隐式继承）。</li>
     * </ul>
     */
    @Select("""
            SELECT
              (SELECT count(*)
                 FROM orgauth_assign.assignment a
                WHERE a.tenant_id = p.tenant_id
                  AND a.position_id = p.position_id
                  AND a.record_status = 'ACTIVE'
                  AND a.transaction_to = 'infinity'::timestamptz
                  AND a.valid_from <= now()
                  AND a.valid_to > now()) AS "inPostCount",
              (SELECT count(*)
                 FROM orgauth_assign.assignment a
                 JOIN orgauth_org.org_isolation_membership ma
                   ON ma.tenant_id = a.tenant_id
                  AND ma.org_unit_id = a.org_unit_id
                  AND ma.transaction_to = 'infinity'::timestamptz
                 JOIN orgauth_org.org_isolation_membership mp
                   ON mp.tenant_id = p.tenant_id
                  AND mp.org_unit_id = p.org_unit_id
                  AND mp.transaction_to = 'infinity'::timestamptz
                WHERE a.tenant_id = p.tenant_id
                  AND a.position_id = p.position_id
                  AND a.record_status = 'ACTIVE'
                  AND a.transaction_to = 'infinity'::timestamptz
                  AND a.valid_from <= now()
                  AND a.valid_to > now()
                  AND ma.isolation_unit_id <> mp.isolation_unit_id) AS "crossUnitCount",
              (SELECT count(*)
                 FROM orgauth_assign.assignment a
                WHERE a.tenant_id = p.tenant_id
                  AND a.org_unit_id = p.org_unit_id
                  AND a.position_id IS NULL
                  AND a.record_status = 'ACTIVE'
                  AND a.transaction_to = 'infinity'::timestamptz
                  AND a.valid_from <= now()
                  AND a.valid_to > now()) AS "emptyPostCount"
              FROM orgauth_org.position p
             WHERE p.tenant_id = #{tenantId}
               AND p.position_id = #{positionId}
               AND p.transaction_to = 'infinity'::timestamptz
             LIMIT 1
            """)
    Map<String, Object> selectImpact(@Param("tenantId") String tenantId,
                                     @Param("positionId") String positionId);

    /** 影响预览里的岗位授权条数（与停用守卫同一口径）。 */
    @Select("""
            SELECT count(1)
              FROM orgauth_authz.role_assignment ra
             WHERE ra.tenant_id = #{tenantId}
               AND ra.carrier_type = 'POSITION'
               AND ra.carrier_id = #{positionId}
               AND ra.transaction_to = 'infinity'::timestamptz
               AND ra.valid_to = 'infinity'::timestamptz
            """)
    long countRoleAssignmentsForImpact(@Param("tenantId") String tenantId,
                                      @Param("positionId") String positionId);

    /* ------------------------------------------------------------------ */
    /* 时点查询（timemachine）：valid 轴按 as_of，事务轴按 as_known_at。      */
    /* 不传时点时仍走上面的原方法，SQL 与结果都不变。                        */
    /* ------------------------------------------------------------------ */

    /**
     * 时点岗位总数：按 {@code position.valid_from/valid_to} 判断该岗位当时是否存在。
     *
     * <p>2026-11-19 虚机实测：as_of=2021-01-01 时组织树 0 节点，岗位列表却有 8 个——
     * 岗位表本身有双时态，只是列表接口没暴露 as_of。</p>
     */
    @Select("""
            <script>
            SELECT count(1)
              FROM orgauth_org.position p
             WHERE p.tenant_id = #{tenantId}
               AND p.valid_from &lt;= #{asOf}
               AND p.valid_to &gt; #{asOf}
            <choose>
                <when test="asKnownAt != null">
               AND p.transaction_from &lt;= #{asKnownAt}
               AND p.transaction_to &gt; #{asKnownAt}
                </when>
                <otherwise>
               AND p.transaction_to = 'infinity'::timestamptz
                </otherwise>
            </choose>
            <if test="orgUnitId != null and orgUnitId != ''">
               AND p.org_unit_id = #{orgUnitId}
            </if>
            <if test="keyword != null and keyword != ''">
               AND (p.position_code ILIKE '%' || #{keyword} || '%'
                    OR p.position_name ILIKE '%' || #{keyword} || '%')
            </if>
            <if test="activeOnly">
               AND p.is_active
            </if>
            </script>
            """)
    long countPageAsOf(@Param("tenantId") String tenantId,
                       @Param("keyword") String keyword,
                       @Param("orgUnitId") String orgUnitId,
                       @Param("activeOnly") boolean activeOnly,
                       @Param("asOf") Instant asOf,
                       @Param("asKnownAt") Instant asKnownAt);

    /** 时点岗位分页列表；在岗人数同样按 as_of 计数，避免"岗位是历史、人数是今天"。 */
    @Select("""
            <script>
            SELECT p.position_id    AS "positionId",
                   p.position_code  AS "positionCode",
                   p.position_name  AS "positionName",
                   p.org_unit_id    AS "orgUnitId",
                   o.org_name       AS "orgUnitName",
                   p.job_family     AS "jobFamily",
                   p.is_active      AS "active",
                   (SELECT count(*)
                      FROM orgauth_assign.assignment a
                     WHERE a.tenant_id = p.tenant_id
                       AND a.position_id = p.position_id
                       AND a.record_status = 'ACTIVE'
                       AND a.transaction_to = 'infinity'::timestamptz
                       AND a.valid_from &lt;= #{asOf}
                       AND a.valid_to &gt; #{asOf}) AS "inPostCount"
              FROM orgauth_org.position p
              LEFT JOIN orgauth_org.org_unit o
                ON o.tenant_id = p.tenant_id
               AND o.org_unit_id = p.org_unit_id
               AND o.transaction_to = 'infinity'::timestamptz
             WHERE p.tenant_id = #{tenantId}
               AND p.valid_from &lt;= #{asOf}
               AND p.valid_to &gt; #{asOf}
            <choose>
                <when test="asKnownAt != null">
               AND p.transaction_from &lt;= #{asKnownAt}
               AND p.transaction_to &gt; #{asKnownAt}
                </when>
                <otherwise>
               AND p.transaction_to = 'infinity'::timestamptz
                </otherwise>
            </choose>
            <if test="orgUnitId != null and orgUnitId != ''">
               AND p.org_unit_id = #{orgUnitId}
            </if>
            <if test="keyword != null and keyword != ''">
               AND (p.position_code ILIKE '%' || #{keyword} || '%'
                    OR p.position_name ILIKE '%' || #{keyword} || '%')
            </if>
            <if test="activeOnly">
               AND p.is_active
            </if>
             ORDER BY o.org_name NULLS LAST, p.position_code
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<Map<String, Object>> selectPageAsOf(@Param("tenantId") String tenantId,
                                             @Param("keyword") String keyword,
                                             @Param("orgUnitId") String orgUnitId,
                                             @Param("activeOnly") boolean activeOnly,
                                             @Param("asOf") Instant asOf,
                                             @Param("asKnownAt") Instant asKnownAt,
                                             @Param("offset") int offset,
                                             @Param("limit") int limit);
}
