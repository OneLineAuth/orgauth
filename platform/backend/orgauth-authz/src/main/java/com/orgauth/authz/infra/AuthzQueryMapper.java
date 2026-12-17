package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;

/**
 * 鉴权评估所需的查询（实现见 {@code mapper/AuthzQueryMapper.xml}）。
 */
@Mapper
public interface AuthzQueryMapper {

    /**
     * 取"某人在某时刻、某动作上的全部授权事实"。
     *
     * <p>五个联接全部带时间轴条件：任职、角色分配、角色权限、角色范围策略都要在
     * {@code asOf} 上有效，且都在 {@code asKnownAt} 的认知范围内。
     * 漏掉任意一条就会出现"用今天的权限判定历史行为"。</p>
     */
    List<AuthzGrantRow> selectGrants(@Param("tenantId") String tenantId,
                                     @Param("partyId") String partyId,
                                     @Param("permissionCode") String permissionCode,
                                     @Param("asOf") Instant asOf,
                                     @Param("asKnownAt") Instant asKnownAt);

    /**
     * 契约 v2.0 §2/§4-S1：只取 {@code subject_context.assignment_id} 这一条任职上的授权。
     *
     * <p><b>为什么新增而不是改写 {@link #selectGrants}</b>：后者是 v1 的"按人取并集"语义，
     * 仍被"当前用户能力面"类查询使用；把它的过滤条件改成 assignment 会静默改变那些查询的结果。
     * 新增一条独立语句，让"按人"与"按任职"在 SQL 层面就分开，任何一处都不会误用。</p>
     *
     * <p>缺了这个 assignment 条件，多任职用户会拿到并集——契约 §11-B1 明确列为破坏性缺陷。</p>
     */

    /** visible-orgs 用：按人取授权，同时包含 ASSIGNMENT 与 POSITION 两种载体。 */
    List<AuthzGrantRow> selectGrantsIncludingPositions(@Param("tenantId") String tenantId,
                                                       @Param("partyId") String partyId,
                                                       @Param("permissionCode") String permissionCode,
                                                       @Param("asOf") Instant asOf,
                                                       @Param("asKnownAt") Instant asKnownAt);

    /** COLLECTION 范围策略展开为当前集合版本的成员组织 ID。 */
    List<String> selectCollectionOrgIds(@Param("tenantId") String tenantId,
                                        @Param("collectionId") String collectionId);

    List<AuthzGrantRow> selectGrantsByAssignment(@Param("tenantId") String tenantId,
                                                 @Param("partyId") String partyId,
                                                 @Param("assignmentId") String assignmentId,
                                                 @Param("permissionCode") String permissionCode,
                                                 @Param("asOf") Instant asOf,
                                                 @Param("asKnownAt") Instant asKnownAt);

    /**
     * ADR-019 §4：POSITION 源。只取"会话任职挂在该岗位"上的授权。
     *
     * <p><b>为什么单独一条而不复用 {@link #selectGrantsByAssignment}</b>：
     * 后者硬编码 {@code carrier_type='ASSIGNMENT'}，是存量行为；在它里面加 POSITION
     * 分支会同时改变 v1/v2 两条路径。本方法与会话任职绑定，{@code position_id}
     * 为空时上层根本不会调用（存量 17 条零额外查询）。</p>
     */
    List<AuthzGrantRow> selectPositionGrantsByAssignment(
            @Param("tenantId") String tenantId,
            @Param("partyId") String partyId,
            @Param("assignmentId") String assignmentId,
            @Param("positionId") String positionId,
            @Param("permissionCode") String permissionCode,
            @Param("asOf") Instant asOf,
            @Param("asKnownAt") Instant asKnownAt);

    /**
     * 取某组织在某视图下的 ltree 路径（ADR-009：label 是 org_unit_id）。
     * 用于把 ORG_TREE 策略翻译成 row_filters 的 UNDER 条件。
     *
     * <p>双轴：{@code asOf} 决定"那一刻路径长什么样"（valid 轴），
     * {@code asKnownAt} 决定"我们当时知道哪一版"（transaction 轴）。两者不可合并。</p>
     */
    String selectOrgPath(@Param("tenantId") String tenantId,
                         @Param("viewId") String viewId,
                         @Param("orgUnitId") String orgUnitId,
                         @Param("asOf") Instant asOf,
                         @Param("asKnownAt") Instant asKnownAt);

    String selectViewId(@Param("tenantId") String tenantId,
                        @Param("viewCode") String viewCode);

    /** 子树展开：valid 轴取 asOf，transaction 轴取 asKnownAt（调用方无时点诉求时两者传同一 now）。 */
    List<String> selectSubtreeOrgIds(@Param("tenantId") String tenantId,
                                     @Param("viewId") String viewId,
                                     @Param("path") String path,
                                     @Param("asOf") Instant asOf,
                                     @Param("asKnownAt") Instant asKnownAt);

    /** 组织边快照：valid 轴取 asOf；S7 决议本方法收 asOf，但 org-snapshot 接口固定传 now()。 */
    List<java.util.Map<String, Object>> selectOrgEdges(@Param("tenantId") String tenantId,
                                                       @Param("viewId") String viewId,
                                                       @Param("asOf") Instant asOf,
                                                       @Param("asKnownAt") Instant asKnownAt);

    /** 全量组织：valid 轴取 asOf，transaction 轴取 asKnownAt。 */
    List<String> selectAllOrgIds(@Param("tenantId") String tenantId,
                                 @Param("viewId") String viewId,
                                 @Param("asOf") Instant asOf,
                                 @Param("asKnownAt") Instant asKnownAt);

    /**
     * 租户的权限策略版本号（冻结包 B8）。
     *
     * <p>为什么判定结果必须回带它：SDK 的本地快照、决策日志、缓存失效都以它为键。
     * 没有版本号，缓存无法确定何时失效，审计也无法证明"当时用的是哪一版策略"。</p>
     */
    Integer selectPolicyVersion(@Param("tenantId") String tenantId);
}
