package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 管理员"切换查看身份"的数据源。
 *
 * <p><b>边界</b>：人员姓名来自 core 共享内核 {@code orgauth_core.party}（与 /auth/me 同源），
 * 任职/组织来自 authz 自己的快照 {@code authz_assignment_snapshot}。组织名称属 org 域，
 * 这里不查 {@code orgauth_org.*}——选择器只回组织 ID，前端用组织树映射名称。</p>
 */
@Mapper
public interface ActAsMapper {

    /**
     * 租户内可选人员：姓名 + 主部门 + 当前任职数。
     *
     * <p>主部门优先取 {@code is_primary=true} 的当前任职；没有主职时取最近生效的一条，
     * 仅用于展示，不参与判定。任职数按 {@code assignment_id} 去重（同一任职的多版快照不重复计数）。</p>
     */
    @Select("""
            SELECT p.party_id     AS "partyId",
                   p.name         AS "partyName",
                   (SELECT s.org_unit_id
                      FROM orgauth_authz.authz_assignment_snapshot s
                     WHERE s.tenant_id = p.tenant_id
                       AND s.party_id = p.party_id
                       AND s.valid_from <= now()
                       AND s.valid_to > now()
                       AND s.transaction_from <= now()
                       AND s.transaction_to > now()
                     ORDER BY s.is_primary DESC, s.valid_from DESC, s.assignment_id
                     LIMIT 1)     AS "primaryOrgUnitId",
                   COALESCE(a.org_unit_ids, '') AS "orgUnitIdsCsv",
                   COALESCE(a.assignment_count, 0) AS "assignmentCount"
              FROM orgauth_core.party p
              LEFT JOIN (
                    SELECT s.party_id,
                           string_agg(DISTINCT s.org_unit_id, ',') AS org_unit_ids,
                           count(DISTINCT s.assignment_id)::int        AS assignment_count
                      FROM orgauth_authz.authz_assignment_snapshot s
                     WHERE s.tenant_id = #{tenantId}
                       AND s.valid_from <= now()
                       AND s.valid_to > now()
                       AND s.transaction_from <= now()
                       AND s.transaction_to > now()
                     GROUP BY s.party_id
              ) a ON a.party_id = p.party_id
             WHERE p.tenant_id = #{tenantId}
               AND p.is_active
             ORDER BY p.name, p.party_id
            """)
    List<ActAsCandidateRow> selectCandidates(@Param("tenantId") String tenantId);

    /** 目标人员的当前任职组织（逗号分隔）；不存在/无任职返回 null。 */
    @Select("""
            SELECT string_agg(DISTINCT s.org_unit_id, ',')
              FROM orgauth_authz.authz_assignment_snapshot s
             WHERE s.tenant_id = #{tenantId}
               AND s.party_id = #{partyId}
               AND s.valid_from <= now()
               AND s.valid_to > now()
               AND s.transaction_from <= now()
               AND s.transaction_to > now()
            """)
    String selectCurrentOrgUnitIds(@Param("tenantId") String tenantId,
                                   @Param("partyId") String partyId);

    /** 目标人员是否存在且启用；返回姓名，否则 null。 */
    @Select("""
            SELECT name FROM orgauth_core.party
             WHERE tenant_id = #{tenantId} AND party_id = #{partyId} AND is_active
            """)
    String selectActivePartyName(@Param("tenantId") String tenantId,
                                 @Param("partyId") String partyId);

    /** 目标人员的主部门（仅展示）。 */
    @Select("""
            SELECT s.org_unit_id
              FROM orgauth_authz.authz_assignment_snapshot s
             WHERE s.tenant_id = #{tenantId}
               AND s.party_id = #{partyId}
               AND s.valid_from <= now()
               AND s.valid_to > now()
               AND s.transaction_from <= now()
               AND s.transaction_to > now()
             ORDER BY s.is_primary DESC, s.valid_from DESC, s.assignment_id
             LIMIT 1
            """)
    String selectPrimaryOrgUnitId(@Param("tenantId") String tenantId,
                                  @Param("partyId") String partyId);
}
