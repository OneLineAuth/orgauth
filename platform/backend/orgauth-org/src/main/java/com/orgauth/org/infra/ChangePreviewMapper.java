package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 变更影响预览所需的只读查询（B3 §2 的 8 类影响面里，DISSOLVE 会用到的那几类）。
 *
 * <p>全部走"当前认知 + 当前 valid 窗口"（transaction_to/valid_to = infinity），
 * 因为预览回答的是"现在按这个变更会发生什么"，不是历史回放。</p>
 */
@Mapper
public interface ChangePreviewMapper {

    /**
     * 取节点在当前树里的 ltree 路径（MOVE 预览要用它判断环、算子树规模）。
     */
    @Select("""
            SELECT path::text FROM orgauth_org.org_hierarchy
            WHERE tenant_id = #{tenantId} AND child_id = #{orgUnitId}
              AND transaction_to = 'infinity'::timestamptz
            ORDER BY version_no DESC LIMIT 1
            """)
    String selectNodePath(@Param("tenantId") String tenantId,
                          @Param("orgUnitId") String orgUnitId);

    /** 取节点当前父节点（MOVE 预览判"原地搬迁"用）。 */
    @Select("""
            SELECT parent_id FROM orgauth_org.org_hierarchy
            WHERE tenant_id = #{tenantId} AND child_id = #{orgUnitId}
              AND transaction_to = 'infinity'::timestamptz
            ORDER BY version_no DESC LIMIT 1
            """)
    String selectNodeParent(@Param("tenantId") String tenantId,
                            @Param("orgUnitId") String orgUnitId);

    /** 取节点当前 depth（LEVEL_CHANGE 判"是否只升降一级"用）。 */
    @Select("""
            SELECT depth FROM orgauth_org.org_hierarchy
            WHERE tenant_id = #{tenantId} AND child_id = #{orgUnitId}
              AND transaction_to = 'infinity'::timestamptz
            ORDER BY version_no DESC LIMIT 1
            """)
    Integer selectNodeDepth(@Param("tenantId") String tenantId,
                            @Param("orgUnitId") String orgUnitId);

    /** 子树节点数（不含自身）。MOVE 会把这些节点的 path 全部重写。 */
    @Select("""
            SELECT count(*) FROM orgauth_org.org_hierarchy
            WHERE tenant_id = #{tenantId}
              AND path <@ #{path}::ltree
              AND child_id <> #{orgUnitId}
              AND transaction_to = 'infinity'::timestamptz
            """)
    int countDescendants(@Param("tenantId") String tenantId,
                         @Param("path") String path,
                         @Param("orgUnitId") String orgUnitId);

    /**
     * 取组织的"当下有效版本"。
     *
     * <p>2026-11-06 修复：原来用 {@code transaction_to='infinity' AND valid_to='infinity'}，
     * 取的是<b>事务轴上最新</b>的版本——如果撤销的生效日在未来，那条 DISSOLVED 的 PLANNED 版本
     * 就会胜出，于是预览把"今天明明还在"的部门判成已撤销（实测踩过）。
     * 正确做法：业务时点用 valid 窗口（now 落在 [valid_from, valid_to) 内），
     * 认识轴只要求 transaction_from <= now（都是当前已知的行），再取最高版本。</p>
     */
    @Select("""
            SELECT org_name          AS "orgName",
                   org_code          AS "orgCode",
                   lifecycle_status  AS "lifecycleStatus",
                   org_nature        AS "orgNature"
            FROM orgauth_org.org_unit
            WHERE tenant_id = #{tenantId}
              AND org_unit_id = #{orgUnitId}
              AND valid_from <= now()
              AND valid_to   >  now()
              AND transaction_from <= now()
            ORDER BY version_no DESC
            LIMIT 1
            """)
    Map<String, Object> selectOrgUnit(@Param("tenantId") String tenantId,
                                      @Param("orgUnitId") String orgUnitId);

    /** 该组织当前在职人数（B3 R03 的依据）。 */
    @Select("""
            SELECT count(*) FROM orgauth_assign.assignment
            WHERE tenant_id = #{tenantId} AND org_unit_id = #{orgUnitId}
              AND transaction_to = 'infinity'::timestamptz
              AND valid_to = 'infinity'::timestamptz
            """)
    int countActiveAssignments(@Param("tenantId") String tenantId,
                               @Param("orgUnitId") String orgUnitId);

    @Select("""
            SELECT a.assignment_id AS "assignmentId",
                   a.party_id      AS "partyId",
                   p.name          AS "partyName",
                   a.is_primary    AS "primary"
            FROM orgauth_assign.assignment a
            JOIN orgauth_core.party p
              ON p.party_id = a.party_id AND p.tenant_id = a.tenant_id
            WHERE a.tenant_id = #{tenantId} AND a.org_unit_id = #{orgUnitId}
              AND a.transaction_to = 'infinity'::timestamptz
              AND a.valid_to = 'infinity'::timestamptz
            ORDER BY a.is_primary DESC, p.name
            """)
    List<Map<String, Object>> selectActiveAssignments(@Param("tenantId") String tenantId,
                                                      @Param("orgUnitId") String orgUnitId);

    /** 直接下级数量（B3 R04：有子部门不能撤销）。 */
    @Select("""
            SELECT count(*) FROM orgauth_org.org_hierarchy
            WHERE tenant_id = #{tenantId} AND parent_id = #{orgUnitId}
              AND transaction_to = 'infinity'::timestamptz
              AND valid_to = 'infinity'::timestamptz
            """)
    int countChildren(@Param("tenantId") String tenantId,
                      @Param("orgUnitId") String orgUnitId);

    /**
     * 该组织上进行中的变更数（B3 R05 / X03 互斥索引的应用层前置提示）。
     *
     * <p>{@code excludeChangeId} 用于执行前的复核：那时工单自己已经是 EXECUTING，
     * 不排除就会<b>被自己拦住</b>（2026-11-06 实测踩过，表现为"执行永远失败且状态仍是 PENDING"）。</p>
     */
    @Select("""
            SELECT count(*) FROM orgauth_org.org_change_event
            WHERE tenant_id = #{tenantId} AND target_org_unit_id = #{orgUnitId}
              AND status IN ('PENDING','EXECUTING','FAILED')
              AND (#{excludeChangeId}::varchar IS NULL OR change_id <> #{excludeChangeId})
            """)
    int countActiveChanges(@Param("tenantId") String tenantId,
                           @Param("orgUnitId") String orgUnitId,
                           @Param("excludeChangeId") String excludeChangeId);

    /** 指向该组织的 ORG_TREE 范围策略数（B3 R08：撤销前必须重新指定）。 */
    @Select("""
            SELECT count(*)
            FROM orgauth_authz.role_scope_policy rsp
            JOIN orgauth_authz.scope_policy sp
              ON sp.policy_id = rsp.policy_id AND sp.tenant_id = rsp.tenant_id
            WHERE rsp.tenant_id = #{tenantId}
              AND sp.is_active
              AND sp.scope_rule_type = 'ORG_TREE'
              AND sp.scope_rule_value ->> 'org_unit_id' = #{orgUnitId}
              AND rsp.transaction_to = 'infinity'::timestamptz
              AND rsp.valid_to = 'infinity'::timestamptz
            """)
    int countTargetedScopePolicies(@Param("tenantId") String tenantId,
                                   @Param("orgUnitId") String orgUnitId);

    /** 该组织人员身上的角色数（"调走就失去权限"的那个数字，业务方最在意）。 */
    @Select("""
            SELECT count(DISTINCT ra.role_id)
            FROM orgauth_authz.role_assignment ra
            WHERE ra.tenant_id = #{tenantId}
              AND ra.carrier_type = 'ASSIGNMENT'
              AND ra.transaction_to = 'infinity'::timestamptz
              AND ra.valid_to = 'infinity'::timestamptz
              AND ra.carrier_id IN (
                  SELECT a.assignment_id FROM orgauth_assign.assignment a
                  WHERE a.tenant_id = #{tenantId} AND a.org_unit_id = #{orgUnitId}
                    AND a.transaction_to = 'infinity'::timestamptz
                    AND a.valid_to = 'infinity'::timestamptz
              )
            """)
    int countRolesOnOrgPeople(@Param("tenantId") String tenantId,
                              @Param("orgUnitId") String orgUnitId);

    /**
     * SPLIT 回滚名单：原工单迁过、且当前仍在该次拆分目标部门里的任职。
     *
     * <p><b>为什么不能像 MERGE 那样"目标部门全员迁回"</b>：拆分目标部门在拆分前
     * 可能本来就有自己的员工，全员迁回会把这些无关人员一起拖走。
     * 这里用 {@code assignment_migration_mark}(change_id, assignment_id) 精确定位，
     * 并 join 原工单的 mapping 确认该人当前确实在拆分目标里。</p>
     */
    @Select("""
            SELECT m.assignment_id AS "assignmentId",
                   a.org_unit_id   AS "targetOrgUnitId"
            FROM orgauth_assign.assignment_migration_mark m
            JOIN orgauth_assign.assignment a
              ON a.assignment_id = m.assignment_id
             AND a.tenant_id = m.tenant_id
             AND a.transaction_to = 'infinity'::timestamptz
             AND a.valid_to = 'infinity'::timestamptz
            JOIN orgauth_org.org_change_mapping cm
              ON cm.tenant_id = m.tenant_id
             AND cm.change_id = m.change_id
             AND cm.entity_type = 'ORG'
             AND cm.target_id = a.org_unit_id
            WHERE m.tenant_id = #{tenantId}
              AND m.change_id = #{changeId}
            ORDER BY a.org_unit_id, m.assignment_id
            """)
    List<Map<String, Object>> selectSplitRollbackAssignments(
            @Param("tenantId") String tenantId,
            @Param("changeId") String changeId);
}
