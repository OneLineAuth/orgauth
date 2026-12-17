package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;

/**
 * 按人员查任职（{@code GET /api/v1/parties/{partyId}/assignments}）。
 *
 * <p>数据只来自本域快照 {@code authz_assignment_snapshot}：TD-007 之后 authz 的运行期
 * 不再读 {@code orgauth_assign.assignment}，这里也不新增跨业务 domain 的读。</p>
 */
@Mapper
public interface PartyAssignmentMapper {

    /**
     * 取每个人在该时点之前的<b>最后一个版本</b>：同一 assignment 可能因改岗/CORE 变更产生多版行，
     * 只返回一版才能让"一人多任职"表现为多条（按 assignment_id 去重），而不是同一任职的多个版本。
     *
     * <p>{@code valid_from <= asOf} 过滤"尚未开始"的任职；{@code valid_to <= asOf} 的行仍返回，
     * 由服务层标 {@code ENDED}，前端据此区分"当前可选的任职"与"历史任职"。</p>
     */
    @Select("""
            SELECT latest."assignmentId", latest."orgUnitId", latest."positionId",
                   latest."validFrom", latest."validTo"
              FROM (
                    SELECT DISTINCT ON (s.assignment_id)
                           s.assignment_id AS "assignmentId",
                           s.org_unit_id   AS "orgUnitId",
                           s.position_id   AS "positionId",
                           s.valid_from    AS "validFrom",
                           s.valid_to      AS "validTo"
                      FROM orgauth_authz.authz_assignment_snapshot s
                     WHERE s.tenant_id = #{tenantId}
                       AND s.party_id = #{partyId}
                       AND s.valid_from <= #{asOf}
                     ORDER BY s.assignment_id, s.valid_from DESC, s.version_no DESC
                   ) latest
             ORDER BY latest."validFrom" DESC, latest."assignmentId"
            """)
    List<PartyAssignmentRow> selectAssignmentsByParty(@Param("tenantId") String tenantId,
                                                      @Param("partyId") String partyId,
                                                      @Param("asOf") Instant asOf);
}
