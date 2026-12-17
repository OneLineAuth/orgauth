package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;

/**
 * 按组织查当前任职（{@code GET /api/v1/org-assignments?org_unit_id=&as_of=}）
 * 与批量在职人数（{@code GET /api/v1/org-assignments/count?org_unit_ids=a,b}）。
 *
 * <p>数据只来自本域快照 {@code authz_assignment_snapshot}，不跨 schema 读
 * {@code orgauth_assign.assignment}（TD-007）。人员姓名取 core 共享的
 * {@code orgauth_core.party}；快照只镜像 {@code position_id}，岗位名由服务层按
 * ADR-013 R10 在管理侧批量补齐（不进入 /check）。</p>
 */
@Mapper
public interface OrgAssignmentMapper {

    /**
     * 同一 assignment 可能因改岗/CORE 变更产生多版行，只取 {@code asOf} 时点上
     * 已经开始且尚未结束的最后一版：{@code valid_from <= asOf < valid_to}。
     *
     * <p>按 assignment 去重后仍保持一人多任职的多行结果，而不是把多段任职压成一条。</p>
     */
    @Select("""
            SELECT latest."assignmentId", latest."partyId", latest."partyName",
                   latest."orgUnitId", latest."positionId", latest."primary",
                   latest."validFrom", latest."validTo"
              FROM (
                    SELECT DISTINCT ON (s.assignment_id)
                           s.assignment_id AS "assignmentId",
                           s.party_id      AS "partyId",
                           p.name          AS "partyName",
                           s.org_unit_id   AS "orgUnitId",
                           s.position_id   AS "positionId",
                           s.is_primary    AS "primary",
                           s.valid_from    AS "validFrom",
                           s.valid_to      AS "validTo"
                      FROM orgauth_authz.authz_assignment_snapshot s
                      LEFT JOIN orgauth_core.party p
                        ON p.tenant_id = s.tenant_id
                       AND p.party_id  = s.party_id
                     WHERE s.tenant_id    = #{tenantId}
                       AND s.org_unit_id  = #{orgUnitId}
                       AND s.valid_from  <= #{asOf}
                       AND s.valid_to     > #{asOf}
                     ORDER BY s.assignment_id, s.version_no DESC
                    ) latest
             ORDER BY latest."primary" DESC, latest."validFrom" DESC, latest."assignmentId"
            """)
    List<OrgAssignmentRow> selectActiveByOrgUnit(@Param("tenantId") String tenantId,
                                                 @Param("orgUnitId") String orgUnitId,
                                                 @Param("asOf") Instant asOf);

    /**
     * 一批组织在 {@code asOf} 时点上的当前有效任职数。
     *
     * <p><b>为什么不在 org 侧 JOIN</b>：任职快照在 {@code orgauth_authz} schema，
     * org 直读会破坏 TD-007；因此计数与明细一样由 authz 提供。</p>
     *
     * <p><b>为什么 COUNT(DISTINCT assignment_id)</b>：同一任职改岗会产生多版快照行，
     * {@code valid_from <= asOf < valid_to} 正常只命中一版；DISTINCT 是对脏数据的兜底，
     * 保证口径与明细接口一致（一行 = 一个任职 = 一个人次）。</p>
     *
     * <p>只返回有任职的组织；调用方负责把未出现的组织补 0。</p>
     */
    @Select("""
            <script>
            SELECT s.org_unit_id AS "orgUnitId",
                   COUNT(DISTINCT s.assignment_id) AS "headcount"
              FROM orgauth_authz.authz_assignment_snapshot s
             WHERE s.tenant_id   = #{tenantId}
               AND s.valid_from &lt;= #{asOf}
               AND s.valid_to    &gt; #{asOf}
               AND s.org_unit_id IN
                   <foreach collection="orgUnitIds" item="id" open="(" separator="," close=")">
                       #{id}
                   </foreach>
             GROUP BY s.org_unit_id
            </script>
            """)
    List<OrgAssignmentCountRow> countActiveByOrgUnits(@Param("tenantId") String tenantId,
                                                      @Param("orgUnitIds") List<String> orgUnitIds,
                                                      @Param("asOf") Instant asOf);
}
