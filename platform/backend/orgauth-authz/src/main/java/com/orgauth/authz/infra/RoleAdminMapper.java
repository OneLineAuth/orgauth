package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;

/**
 * 角色授权管理所需的读写（注解 SQL：都是单条短语句，不需要 XML）。
 *
 * <p><b>为什么这里用"直接 INSERT 时态行"而不是复用 AbstractTemporalRepository</b>：
 * role_permission / role_assignment 的"新版本"语义与 org_unit 不同——它们的业务列是
 * 不可变的（role_id / permission_id / carrier 都是授予关系的主键部分），
 * 变更只能是"新增一条关系"或"闭合一条关系"，没有"改业务列"这回事。
 * 套用时态模板会引入一个永远不会被用到的 closeAndInsert 分支。</p>
 */
@Mapper
public interface RoleAdminMapper {

    @Select("""
            SELECT role_id FROM orgauth_authz.role
            WHERE tenant_id = #{tenantId} AND role_code = #{roleCode} AND is_active
            """)
    String selectRoleIdByCode(@Param("tenantId") String tenantId, @Param("roleCode") String roleCode);

    @Select("""
            SELECT permission_id FROM orgauth_authz.permission
            WHERE tenant_id = #{tenantId} AND permission_code = #{permissionCode} AND is_active
            """)
    String selectPermissionIdByCode(@Param("tenantId") String tenantId,
                                    @Param("permissionCode") String permissionCode);

    /** 当前是否已存在该角色-载体关系（唯一索引 uk_role_assignment_current 兜底）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.role_assignment
            WHERE tenant_id = #{tenantId} AND role_id = #{roleId}
              AND carrier_type = #{carrierType} AND carrier_id = #{carrierId}
              AND transaction_to = 'infinity'::timestamptz
              AND valid_to = 'infinity'::timestamptz
            """)
    int countCurrentRoleAssignment(@Param("tenantId") String tenantId,
                                   @Param("roleId") String roleId,
                                   @Param("carrierType") String carrierType,
                                   @Param("carrierId") String carrierId);

    /**
     * 该岗位当前在岗人数（ADR-019 T4 / 验收 #17，仅管理侧二次确认闸门）。
     *
     * <p>读 authz 自己的 {@code authz_assignment_snapshot}，不跨 schema 读 assign：
     * 快照已镜像 {@code position_id}（V35），口径与影响预览一致（认知轴当前行 +
     * 业务轴当前生效）。空岗位为 0。</p>
     */
    @Select("""
            SELECT count(1) FROM orgauth_authz.authz_assignment_snapshot
            WHERE tenant_id = #{tenantId}
              AND position_id = #{positionId}
              AND transaction_to = 'infinity'::timestamptz
              AND valid_from <= now()
              AND valid_to > now()
            """)
    long countCurrentAssignmentsByPosition(@Param("tenantId") String tenantId,
                                           @Param("positionId") String positionId);

    /** 当前是否已存在该角色-权限关系（唯一索引 uk_role_permission_current 兜底）。 */
    @Select("""
            SELECT count(1) FROM orgauth_authz.role_permission
            WHERE tenant_id = #{tenantId} AND role_id = #{roleId} AND permission_id = #{permissionId}
              AND transaction_to = 'infinity'::timestamptz
            """)
    int countCurrentRolePermission(@Param("tenantId") String tenantId,
                                   @Param("roleId") String roleId,
                                   @Param("permissionId") String permissionId);

    @Insert("""
            INSERT INTO orgauth_authz.role_permission
                (role_permission_id, tenant_id, role_id, permission_id, record_status, version_no,
                 valid_from, valid_to, transaction_from, transaction_to,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{roleId}, #{permissionId}, 'ACTIVE', 1,
                 #{effectiveFrom}, 'infinity'::timestamptz, #{now}, 'infinity'::timestamptz,
                 #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertRolePermission(@Param("id") String id,
                             @Param("tenantId") String tenantId,
                             @Param("roleId") String roleId,
                             @Param("permissionId") String permissionId,
                             @Param("effectiveFrom") Instant effectiveFrom,
                             @Param("now") Instant now,
                             @Param("actorId") String actorId);

    @Insert("""
            INSERT INTO orgauth_authz.role_assignment
                (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id, record_status, version_no,
                 valid_from, valid_to, transaction_from, transaction_to,
                 created_by, created_at, updated_by, updated_at)
            VALUES
                (#{id}, #{tenantId}, #{roleId}, #{carrierType}, #{carrierId}, 'ACTIVE', 1,
                 #{effectiveFrom}, 'infinity'::timestamptz, #{now}, 'infinity'::timestamptz,
                 #{actorId}, #{now}, #{actorId}, #{now})
            """)
    int insertRoleAssignment(@Param("id") String id,
                             @Param("tenantId") String tenantId,
                             @Param("roleId") String roleId,
                             @Param("carrierType") String carrierType,
                             @Param("carrierId") String carrierId,
                             @Param("effectiveFrom") Instant effectiveFrom,
                             @Param("now") Instant now,
                             @Param("actorId") String actorId);

    /**
     * B8：策略变更必须同事务递增租户的 policy_version。
     *
     * <p>没有这一步，SDK 的本地快照永远不会失效 —— 改了权限，业务系统还在按旧快照判定，
     * 而且没有任何一方会报错。</p>
     */
    @Update("""
            UPDATE orgauth_core.tenant
               SET policy_version = policy_version + 1,
                   updated_by = #{actorId},
                   updated_at = #{now}
             WHERE tenant_id = #{tenantId}
            """)
    int bumpPolicyVersion(@Param("tenantId") String tenantId,
                          @Param("actorId") String actorId,
                          @Param("now") Instant now);

    /**
     * 回收权限：<b>闭合</b>当前关系行，不做物理删除。
     *
     * <p>这就是双时态里"删除即撤销"的落地：valid_to 与 transaction_to 都闭合，
     * record_status 置 SUPERSEDED。历史仍然可以查到"这一权限在什么时候被谁收回"，
     * 而 {@code DELETE} 会让这段历史彻底消失。</p>
     *
     * @return 受影响行数；0 表示当前本来就没有这条授予关系
     */
    @Update("""
            UPDATE orgauth_authz.role_permission
               SET valid_to       = #{effectiveFrom},
                   transaction_to = #{now},
                   record_status  = 'SUPERSEDED',
                   updated_by     = #{actorId},
                   updated_at     = #{now}
             WHERE tenant_id = #{tenantId}
               AND role_id = #{roleId}
               AND permission_id = #{permissionId}
               AND transaction_to = 'infinity'::timestamptz
               AND valid_to = 'infinity'::timestamptz
            """)
    int revokeRolePermission(@Param("tenantId") String tenantId,
                             @Param("roleId") String roleId,
                             @Param("permissionId") String permissionId,
                             @Param("effectiveFrom") Instant effectiveFrom,
                             @Param("now") Instant now,
                             @Param("actorId") String actorId);

    /**
     * 租户全部权限项 + "该角色是否已授予"（契约 §6 的 permissions 元素）。
     *
     * <p>返回<b>全量</b>而不是只返回已授予的：前端要渲染一棵可勾选的权限树，
     * 只给已授予的会导致"未授予的权限点根本看不见"，用户没法勾。</p>
     */
    @Select("""
            SELECT p.permission_code AS "permissionCode",
                   p.permission_name AS "permissionName",
                   EXISTS (
                       SELECT 1 FROM orgauth_authz.role_permission rp
                       WHERE rp.tenant_id = p.tenant_id
                         AND rp.permission_id = p.permission_id
                         AND rp.role_id = #{roleId}
                         AND rp.transaction_to = 'infinity'::timestamptz
                         AND rp.valid_to = 'infinity'::timestamptz
                   ) AS "granted"
            FROM orgauth_authz.permission p
            WHERE p.tenant_id = #{tenantId} AND p.is_active
            ORDER BY p.permission_code
            """)
    List<java.util.Map<String, Object>> selectPermissionBindings(@Param("tenantId") String tenantId,
                                                                 @Param("roleId") String roleId);

    /**
     * 租户内角色总数（列表分页用）。
     *
     * <p>keyword 按 role_code / role_name 模糊匹配；activeOnly 为 true 时只看启用角色。
     * 用 {@code <script>} 而不是另建 XML：与相邻单条短语句保持一致，避免同一 Mapper
     * 一半注解一半 XML 的分裂。</p>
     */
    @Select("""
            <script>
            SELECT count(1)
              FROM orgauth_authz.role r
             WHERE r.tenant_id = #{tenantId}
            <if test="keyword != null and keyword != ''">
               AND (r.role_code ILIKE '%' || #{keyword} || '%'
                    OR r.role_name ILIKE '%' || #{keyword} || '%')
            </if>
            <if test="activeOnly">
               AND r.is_active
            </if>
            </script>
            """)
    int countRoles(@Param("tenantId") String tenantId,
                   @Param("keyword") String keyword,
                   @Param("activeOnly") boolean activeOnly);

    /** 租户内角色分页列表；只返回列表需要的四列，不把整行带出。 */
    @Select("""
            <script>
            SELECT r.role_code AS "roleCode",
                   r.role_name AS "roleName",
                   r.scope_type AS "scopeType",
                   r.is_active AS "isActive"
              FROM orgauth_authz.role r
             WHERE r.tenant_id = #{tenantId}
            <if test="keyword != null and keyword != ''">
               AND (r.role_code ILIKE '%' || #{keyword} || '%'
                    OR r.role_name ILIKE '%' || #{keyword} || '%')
            </if>
            <if test="activeOnly">
               AND r.is_active
            </if>
             ORDER BY r.role_code
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<java.util.Map<String, Object>> selectRolePage(@Param("tenantId") String tenantId,
                                                       @Param("keyword") String keyword,
                                                       @Param("activeOnly") boolean activeOnly,
                                                       @Param("offset") int offset,
                                                       @Param("limit") int limit);

    /**
     * 角色详情（含权限数量与当前分配数）。
     *
     * <p>这里<b>不过滤 is_active</b>：详情按 role_code 查，停用角色也要能查看，
     * 否则列表里点开一个停用角色会变成 404。</p>
     */
    @Select("""
            SELECT r.role_id AS "roleId",
                   r.role_code AS "roleCode",
                   r.role_name AS "roleName",
                   r.scope_type AS "scopeType",
                   r.is_active AS "isActive",
                   (SELECT count(1)
                      FROM orgauth_authz.role_permission rp
                     WHERE rp.tenant_id = r.tenant_id
                       AND rp.role_id = r.role_id
                       AND rp.transaction_to = 'infinity'::timestamptz
                       AND rp.valid_to = 'infinity'::timestamptz) AS "permissionCount",
                   (SELECT count(1)
                      FROM orgauth_authz.role_assignment ra
                     WHERE ra.tenant_id = r.tenant_id
                       AND ra.role_id = r.role_id
                       AND ra.transaction_to = 'infinity'::timestamptz
                       AND ra.valid_to = 'infinity'::timestamptz) AS "assignmentCount"
              FROM orgauth_authz.role r
             WHERE r.tenant_id = #{tenantId}
               AND r.role_code = #{roleCode}
            """)
    java.util.Map<String, Object> selectRoleDetail(@Param("tenantId") String tenantId,
                                                   @Param("roleCode") String roleCode);

    /** 停用前置查询：角色是否存在、当前是否启用（不过滤 is_active，用于幂等判断）。 */
    @Select("""
            SELECT r.role_id AS "roleId",
                   r.is_active AS "isActive"
              FROM orgauth_authz.role r
             WHERE r.tenant_id = #{tenantId}
               AND r.role_code = #{roleCode}
            """)
    java.util.Map<String, Object> selectRoleState(@Param("tenantId") String tenantId,
                                                  @Param("roleCode") String roleCode);

    /**
     * 未闭合（热）的分配行数 —— 停用角色的阻断条件。
     *
     * <p>"未闭合"同时看双时态两列：{@code transaction_to} 未闭合表示系统当前仍认为这条关系存在；
     * {@code valid_to} 未闭合表示业务上尚未失效。任一列闭合都说明关系已被回收，
     * 不再阻断停用。</p>
     */
    @Select("""
            SELECT count(1)
              FROM orgauth_authz.role_assignment
             WHERE tenant_id = #{tenantId}
               AND role_id = #{roleId}
               AND transaction_to = 'infinity'::timestamptz
               AND valid_to = 'infinity'::timestamptz
            """)
    int countOpenRoleAssignments(@Param("tenantId") String tenantId,
                                 @Param("roleId") String roleId);

    /**
     * 停用角色：{@code is_active = FALSE}，不物理删除。
     *
     * <p>{@code AND is_active} 让重复停用返回 0 行，供服务层做幂等判断；
     * 同时避免并发下两个请求都写审计。</p>
     */
    @Update("""
            UPDATE orgauth_authz.role
               SET is_active = FALSE,
                   updated_by = #{actorId},
                   updated_at = #{now}
             WHERE tenant_id = #{tenantId}
               AND role_id = #{roleId}
               AND is_active
            """)
    int disableRole(@Param("tenantId") String tenantId,
                    @Param("roleId") String roleId,
                    @Param("actorId") String actorId,
                    @Param("now") Instant now);

    /**
     * 角色分配列表总数。
     *
     * <p>{@code includeHistory=false} 是控制台默认视图：只算"当前认知（事务轴未闭合）
     * 且业务上未到期"的行。待生效的行（{@code valid_from > now}）属于未到期，必须计入，
     * 否则列表看不到 PENDING；回收后的行 {@code valid_to <= now}，自然被排除。</p>
     */
    @Select("""
            <script>
            SELECT count(1)
              FROM orgauth_authz.role_assignment ra
             WHERE ra.tenant_id = #{tenantId}
               AND ra.role_id = #{roleId}
            <if test="carrierType != null and carrierType != ''">
               AND ra.carrier_type = #{carrierType}
            </if>
            <if test="!includeHistory">
               AND ra.transaction_to = 'infinity'::timestamptz
               AND ra.valid_to > #{now}
            </if>
            </script>
            """)
    long countRoleAssignments(@Param("tenantId") String tenantId,
                              @Param("roleId") String roleId,
                              @Param("carrierType") String carrierType,
                              @Param("includeHistory") boolean includeHistory,
                              @Param("now") Instant now);

    /**
     * 角色分配分页列表。
     *
     * <p>载体是任职时，party/org 从<b>本域任职快照</b>取（取最新版本，避免一版一行）；
     * 组织名称不取：authz 没有组织名称快照，跨业务 domain 直读被 TD-007 禁止，
     * 取不到就留 null。party_name 走 {@code orgauth_core.party}——ADR-013 R1 已登记的
     * 共享平台读（与 {@code AuthMeMapper.selectPartyName} 同一口径），不是 org/assign 业务域直连。</p>
     */
    @Select("""
            <script>
            SELECT ra.role_assignment_id AS "assignmentId",
                   ra.carrier_type       AS "carrierType",
                   ra.carrier_id         AS "carrierId",
                   a.party_id            AS "partyId",
                   p.name                AS "partyName",
                   a.org_unit_id         AS "orgUnitId",
                   ra.valid_from         AS "effectiveFrom",
                   ra.valid_to           AS "effectiveTo",
                   ra.transaction_to     AS "transactionTo",
                   ra.created_at         AS "createdAt"
              FROM orgauth_authz.role_assignment ra
              LEFT JOIN LATERAL (
                    SELECT s.party_id, s.org_unit_id
                      FROM orgauth_authz.authz_assignment_snapshot s
                     WHERE s.tenant_id = ra.tenant_id
                       AND s.assignment_id = ra.carrier_id
                       AND s.transaction_to = 'infinity'::timestamptz
                     ORDER BY s.version_no DESC
                     LIMIT 1
                   ) a ON ra.carrier_type = 'ASSIGNMENT'
              LEFT JOIN orgauth_core.party p
                ON p.tenant_id = ra.tenant_id
               AND p.party_id = a.party_id
             WHERE ra.tenant_id = #{tenantId}
               AND ra.role_id = #{roleId}
            <if test="carrierType != null and carrierType != ''">
               AND ra.carrier_type = #{carrierType}
            </if>
            <if test="!includeHistory">
               AND ra.transaction_to = 'infinity'::timestamptz
               AND ra.valid_to > #{now}
            </if>
             ORDER BY ra.created_at DESC, ra.role_assignment_id
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<RoleAssignmentRow> selectRoleAssignmentPage(@Param("tenantId") String tenantId,
                                                     @Param("roleId") String roleId,
                                                     @Param("carrierType") String carrierType,
                                                     @Param("includeHistory") boolean includeHistory,
                                                     @Param("now") Instant now,
                                                     @Param("offset") int offset,
                                                     @Param("limit") int limit);

    /**
     * 批量反查 ASSIGNMENT 载体的人员/组织信息。
     *
     * <p>角色分配行只存 {@code carrier_id=assignment_id}，人员姓名不在 role_assignment 里；
     * 这里按 {@code carrier_id = snapshot.assignment_id} 从本域快照取<b>最新一版</b>，
     * 再经 ADR-013 R1 的 {@code core.party} 取姓名。不能用 {@code transaction_to='infinity'}
     * 单条件过滤：正在闭合/历史版本的分配行也应能显示出人员，否则控制台会出现“—”。</p>
     *
     * <p>列表 SQL 里已经 LEFT JOIN 了一份；这个方法作为服务层的兜底与显式字段来源，
     * 两者结果一致，但即便 JOIN 因快照版本/权限条件漏行，人员仍能显示。</p>
     */
    @Select("""
            <script>
            SELECT DISTINCT ON (s.assignment_id)
                   s.assignment_id AS "assignmentId",
                   s.party_id      AS "partyId",
                   p.name          AS "partyName",
                   s.org_unit_id   AS "orgUnitId"
              FROM orgauth_authz.authz_assignment_snapshot s
              LEFT JOIN orgauth_core.party p
                ON p.tenant_id = s.tenant_id
               AND p.party_id = s.party_id
             WHERE s.tenant_id = #{tenantId}
               AND s.assignment_id IN
               <foreach collection="assignmentIds" item="id" open="(" separator="," close=")">
                   #{id}
               </foreach>
             ORDER BY s.assignment_id,
                      (s.transaction_to = 'infinity'::timestamptz) DESC,
                      s.version_no DESC
            </script>
            """)
    List<AssignmentCarrierRow> selectAssignmentCarriers(
            @Param("tenantId") String tenantId,
            @Param("assignmentIds") List<String> assignmentIds);

    /**
     * 回收前置查询：必须同时命中 {@code role_id}。
     *
     * <p>带上 role_id 是为了让"不属于该角色"与"不存在"返回同一个 404，
     * 不泄露"该 assignmentId 存在但属于别的角色"。不加 {@code transaction_to} 过滤：
     * 已闭合的行要能被读到，供幂等分支返回 {@code already_closed=true}。</p>
     */
    @Select("""
            SELECT ra.role_assignment_id AS "assignmentId",
                   ra.carrier_type       AS "carrierType",
                   ra.carrier_id         AS "carrierId",
                   ra.valid_from         AS "effectiveFrom",
                   ra.valid_to           AS "effectiveTo",
                   ra.transaction_to     AS "transactionTo"
              FROM orgauth_authz.role_assignment ra
             WHERE ra.tenant_id = #{tenantId}
               AND ra.role_assignment_id = #{assignmentId}
               AND ra.role_id = #{roleId}
             ORDER BY ra.version_no DESC
             LIMIT 1
            """)
    RoleAssignmentRow selectRoleAssignmentForRevoke(@Param("tenantId") String tenantId,
                                                    @Param("roleId") String roleId,
                                                    @Param("assignmentId") String assignmentId);

    /**
     * 回收角色分配：<b>闭合</b>，不物理删除。
     *
     * <p>业务轴写 {@code valid_to=closedAt}，认知轴写 {@code transaction_to=now}，
     * {@code record_status} 置 SUPERSEDED。只以 {@code transaction_to='infinity'} 做 CAS：
     * 并发下只有一个请求能闭合成功，另一个走幂等分支，不写第二条审计。</p>
     *
     * <p>{@code closedAt} 正常情况下就是 now；待生效分配（{@code valid_from} 在未来）会被服务层
     * 推到 {@code valid_from} 之后，避免撞 {@code ck_ra_valid_range}（valid_from < valid_to）。</p>
     */
    @Update("""
            UPDATE orgauth_authz.role_assignment
               SET valid_to       = #{closedAt},
                   transaction_to = #{now},
                   record_status  = 'SUPERSEDED',
                   updated_by     = #{actorId},
                   updated_at     = #{now}
             WHERE tenant_id = #{tenantId}
               AND role_assignment_id = #{assignmentId}
               AND role_id = #{roleId}
               AND transaction_to = 'infinity'::timestamptz
            """)
    int revokeRoleAssignment(@Param("tenantId") String tenantId,
                             @Param("roleId") String roleId,
                             @Param("assignmentId") String assignmentId,
                             @Param("closedAt") Instant closedAt,
                             @Param("now") Instant now,
                             @Param("actorId") String actorId);

    /**
     * 当前策略版本：回收成功后要把它回给前端。
     *
     * <p>{@code bumpPolicyVersion} 只返回受影响行数（恒为 1），拿不到新版本号；
     * 必须在同一事务里再读一次，否则前端拿到的"新值"会退回旧值，缓存失效判断失真。</p>
     */
    @Select("""
            SELECT policy_version FROM orgauth_core.tenant WHERE tenant_id = #{tenantId}
            """)
    Long selectPolicyVersion(@Param("tenantId") String tenantId);

    /**
     * 该角色的数据范围策略（契约 §6 的 scope_policies 元素）。
     *
     * <p>{@code orphaned} 只对 ORG_TREE 有意义：指向的组织在当前树里找不到（被撤销/未挂载）时为 true，
     * 前端据此显红并阻止保存（B3 §3.4 / R08）。</p>
     */
    @Select("""
            SELECT sp.policy_id AS "policyId",
                   sp.scope_rule_type AS "scopeRuleType",
                   vd.view_code AS "viewCode",
                   p.permission_code AS "permissionCode",
                   sp.scope_rule_value::text AS "ruleValue",
                   CASE WHEN sp.is_active THEN 'ACTIVE' ELSE 'DISABLED' END AS "status",
                   CASE WHEN sp.scope_rule_type <> 'ORG_TREE' THEN FALSE
                        ELSE NOT EXISTS (
                            SELECT 1 FROM orgauth_authz.authz_org_path_snapshot h
                            WHERE h.tenant_id = sp.tenant_id
                              AND h.child_id = sp.scope_rule_value ->> 'org_unit_id'
                              AND h.transaction_to = 'infinity'::timestamptz
                              AND h.valid_to = 'infinity'::timestamptz
                        )
                   END AS "orphaned"
            FROM orgauth_authz.role_scope_policy rsp
            JOIN orgauth_authz.scope_policy sp
              ON sp.policy_id = rsp.policy_id AND sp.tenant_id = rsp.tenant_id
            LEFT JOIN orgauth_authz.permission p
              ON p.permission_id = rsp.permission_id AND p.tenant_id = rsp.tenant_id
            LEFT JOIN orgauth_authz.authz_org_view_snapshot vd
              ON vd.view_id = sp.view_id AND vd.tenant_id = sp.tenant_id
            WHERE rsp.tenant_id = #{tenantId}
              AND rsp.role_id = #{roleId}
              AND rsp.transaction_to = 'infinity'::timestamptz
              AND rsp.valid_to = 'infinity'::timestamptz
            ORDER BY sp.policy_id
            """)
    List<java.util.Map<String, Object>> selectScopePolicies(@Param("tenantId") String tenantId,
                                                            @Param("roleId") String roleId);

    /* ------------------------------------------------------------------ */
    /* 时点分配列表（timemachine）：按 role_assignment 的 valid 轴 + 事务轴。 */
    /* 不传时点的调用仍走上面的原方法，SQL 与结果完全不变。                  */
    /* ------------------------------------------------------------------ */

    /**
     * 时点角色分配总数：该角色在 {@code as_of} 当时有效的分配条数。
     *
     * <p>2026-11-19 虚机实测：as_of=2021-01-01 时组织树与 /check 都已是"0/拒绝"，
     * 但角色分配列表仍返回 1 条——role_assignment 本身是双时态，接口没暴露 as_of。</p>
     */
    @Select("""
            <script>
            SELECT count(1)
              FROM orgauth_authz.role_assignment ra
             WHERE ra.tenant_id = #{tenantId}
               AND ra.role_id = #{roleId}
               AND ra.valid_from &lt;= #{asOf}
               AND ra.valid_to &gt; #{asOf}
            <if test="carrierType != null and carrierType != ''">
               AND ra.carrier_type = #{carrierType}
            </if>
            <choose>
                <when test="asKnownAt != null">
               AND ra.transaction_from &lt;= #{asKnownAt}
               AND ra.transaction_to &gt; #{asKnownAt}
                </when>
                <otherwise>
               AND ra.transaction_to = 'infinity'::timestamptz
                </otherwise>
            </choose>
            </script>
            """)
    long countRoleAssignmentsAsOf(@Param("tenantId") String tenantId,
                                  @Param("roleId") String roleId,
                                  @Param("carrierType") String carrierType,
                                  @Param("asOf") Instant asOf,
                                  @Param("asKnownAt") Instant asKnownAt);

    /**
     * 时点角色分配分页列表。
     *
     * <p>与 {@link #selectRoleAssignmentPage} 的字段/联表完全一致，只把
     * "当前可用"换成"该时点有效"：{@code valid_from <= as_of < valid_to}；
     * 事务轴在无 as_known_at 时取热行，有则按认识时点切片。</p>
     */
    @Select("""
            <script>
            SELECT ra.role_assignment_id AS "assignmentId",
                   ra.carrier_type       AS "carrierType",
                   ra.carrier_id         AS "carrierId",
                   a.party_id            AS "partyId",
                   p.name                AS "partyName",
                   a.org_unit_id         AS "orgUnitId",
                   ra.valid_from         AS "effectiveFrom",
                   ra.valid_to           AS "effectiveTo",
                   ra.transaction_to     AS "transactionTo",
                   ra.created_at         AS "createdAt"
              FROM orgauth_authz.role_assignment ra
              LEFT JOIN LATERAL (
                    SELECT s.party_id, s.org_unit_id
                      FROM orgauth_authz.authz_assignment_snapshot s
                     WHERE s.tenant_id = ra.tenant_id
                       AND s.assignment_id = ra.carrier_id
                       AND s.transaction_to = 'infinity'::timestamptz
                     ORDER BY s.version_no DESC
                     LIMIT 1
                   ) a ON ra.carrier_type = 'ASSIGNMENT'
              LEFT JOIN orgauth_core.party p
                ON p.tenant_id = ra.tenant_id
               AND p.party_id = a.party_id
             WHERE ra.tenant_id = #{tenantId}
               AND ra.role_id = #{roleId}
               AND ra.valid_from &lt;= #{asOf}
               AND ra.valid_to &gt; #{asOf}
            <if test="carrierType != null and carrierType != ''">
               AND ra.carrier_type = #{carrierType}
            </if>
            <choose>
                <when test="asKnownAt != null">
               AND ra.transaction_from &lt;= #{asKnownAt}
               AND ra.transaction_to &gt; #{asKnownAt}
                </when>
                <otherwise>
               AND ra.transaction_to = 'infinity'::timestamptz
                </otherwise>
            </choose>
             ORDER BY ra.created_at DESC, ra.role_assignment_id
             LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<RoleAssignmentRow> selectRoleAssignmentPageAsOf(
            @Param("tenantId") String tenantId,
            @Param("roleId") String roleId,
            @Param("carrierType") String carrierType,
            @Param("asOf") Instant asOf,
            @Param("asKnownAt") Instant asKnownAt,
            @Param("offset") int offset,
            @Param("limit") int limit);
}
