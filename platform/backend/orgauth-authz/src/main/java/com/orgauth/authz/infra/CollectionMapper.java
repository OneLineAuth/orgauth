package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;

/**
 * 集合型授权对象的持久化入口（ADR-016，V27/V28 已就绪，本类不改表结构）。
 *
 * <p><b>三条边界写进方法签名与 SQL：</b></p>
 * <ol>
 *   <li><b>判定热路径只取 version + 计数</b>：{@link #selectCollectionForCheck} 只回
 *       定义/版本/计数，{@link #sumVisibleUnitCounts} 只读预聚合计数表（V29）
 *       并回一个 int；成员 id 列表只出现在 {@link #selectSnapshotOrgUnitIds}（展开接口专用）。
 *       判定路径调用它即为缺陷（测试用 mock 断言未调用）。</li>
 *   <li><b>只读本 schema 快照</b>：规则求值只查 {@code authz_org_path_snapshot} 与
 *       {@code authz_org_isolation_snapshot}；SQL 中不出现 {@code orgauth_org.} /
 *       {@code orgauth_core.}（ADR-013 / ADR-016 §8）。</li>
 *   <li><b>版本整体切换</b>：{@link #updateCollectionSwitch} 用
 *       {@code current_version = expectedVersion} 做 CAS，避免并发物化写花。</li>
 * </ol>
 */
@Mapper
public interface CollectionMapper {

    int countByCode(@Param("tenantId") String tenantId,
                    @Param("collectionCode") String collectionCode);

    int insertCollection(@Param("collectionId") String collectionId,
                         @Param("tenantId") String tenantId,
                         @Param("collectionCode") String collectionCode,
                         @Param("collectionName") String collectionName,
                         @Param("actorId") String actorId,
                         @Param("now") Instant now);

    CollectionRow selectCollection(@Param("tenantId") String tenantId,
                                   @Param("collectionId") String collectionId);

    /**
     * 判定热路径的唯一集合点查：<b>只投影 version / member_count / is_active</b>。
     * 不允许在这里 JOIN 成员表，也不允许顺手带出成员 id。
     */
    CollectionRow selectCollectionForCheck(@Param("tenantId") String tenantId,
                                           @Param("collectionId") String collectionId);

    /** 物化前取集合定义并加行锁：同集合的并发物化必须串行，版本号才不会撞车。 */
    CollectionRow selectCollectionForUpdate(@Param("tenantId") String tenantId,
                                            @Param("collectionId") String collectionId);

    /** 管理端列表：含 member_count / current_version。 */
    List<CollectionRow> selectCollections(@Param("tenantId") String tenantId);

    /** 整体切换当前版本与成员数（CAS，不半更新）。 */
    int updateCollectionSwitch(@Param("tenantId") String tenantId,
                               @Param("collectionId") String collectionId,
                               @Param("expectedVersion") int expectedVersion,
                               @Param("newVersion") int newVersion,
                               @Param("memberCount") int memberCount,
                               @Param("actorId") String actorId,
                               @Param("now") Instant now);

    /** 当前显式成员（只回 org_unit_id：物化不需要 member_id）。 */
    List<String> selectCurrentExplicitOrgUnitIds(@Param("tenantId") String tenantId,
                                                 @Param("collectionId") String collectionId);

    /** 当前规则定义（版本整体切换时一次性读取）。 */
    List<CollectionRuleRow> selectCurrentRules(@Param("tenantId") String tenantId,
                                              @Param("collectionId") String collectionId);

    /** 闭合旧行（不物理删除）：显式成员变更 = 闭合 + 插新行，同事务。 */
    int closeCurrentExplicitMember(@Param("tenantId") String tenantId,
                                   @Param("collectionId") String collectionId,
                                   @Param("orgUnitId") String orgUnitId,
                                   @Param("actorId") String actorId,
                                   @Param("now") Instant now);

    int insertExplicitMember(@Param("memberId") String memberId,
                             @Param("tenantId") String tenantId,
                             @Param("collectionId") String collectionId,
                             @Param("orgUnitId") String orgUnitId,
                             @Param("versionNo") int versionNo,
                             @Param("actorId") String actorId,
                             @Param("now") Instant now);

    int insertRule(@Param("ruleId") String ruleId,
                   @Param("tenantId") String tenantId,
                   @Param("collectionId") String collectionId,
                   @Param("ruleType") String ruleType,
                   @Param("orgUnitId") String orgUnitId,
                   @Param("viewId") String viewId,
                   @Param("depth") Integer depth,
                   @Param("ruleValue") String ruleValue,
                   @Param("actorId") String actorId,
                   @Param("now") Instant now);

    /** 新版本一次性写入；同事务整体切换，不存在「删了一半」的中间态。 */
    int insertSnapshotRows(@Param("rows") List<CollectionSnapshotRow> rows);

    int countSnapshotMembers(@Param("tenantId") String tenantId,
                             @Param("collectionId") String collectionId,
                             @Param("collectionVersion") int collectionVersion);

    /**
     * 物化时同步生成按隔离单元预聚合的计数（V29/P0-2）。与快照写入同事务，
     * 新版本整体切换前完成，判定侧永远看到自洽的计数。
     */
    int insertUnitCounts(@Param("tenantId") String tenantId,
                         @Param("collectionId") String collectionId,
                         @Param("collectionVersion") int collectionVersion,
                         @Param("at") Instant at);

    /**
     * 物化时同步生成按「策略视图 × 隔离单元」预聚合的计数（V29/P0-2）。
     * 视图成员关系冻结在物化时点，保留 {@code view_id} 过滤语义。
     */
    int insertViewUnitCounts(@Param("tenantId") String tenantId,
                             @Param("collectionId") String collectionId,
                             @Param("collectionVersion") int collectionVersion,
                             @Param("at") Instant at);

    /**
     * 判定计数：按可见单元 SUM 预聚合计数（V29/P0-2）。
     *
     * <p><b>只读计数表</b>：{@code collection_view_unit_count}（viewId 非空）或
     * {@code collection_unit_count}，1–2 行聚合；不扫描
     * {@code authz_collection_member_snapshot}，也不再读 {@code authz_org_path_snapshot}。</p>
     *
     * @param visibleUnitIds 主体单元 ∪ 本次穿透目标单元
     * @param viewId         策略视图；非空时按视图维度计数
     */
    int sumVisibleUnitCounts(@Param("tenantId") String tenantId,
                             @Param("collectionId") String collectionId,
                             @Param("collectionVersion") int collectionVersion,
                             @Param("visibleUnitIds") List<String> visibleUnitIds,
                             @Param("viewId") String viewId);

    /**
     * 展开接口专用：<b>只在列表侧</b>返回按主体可见单元过滤后的成员 id。
     * 判定路径不得调用（ADR-016 D8 / 测试 5）。
     */
    List<String> selectSnapshotOrgUnitIds(@Param("tenantId") String tenantId,
                                          @Param("collectionId") String collectionId,
                                          @Param("collectionVersion") int collectionVersion,
                                          @Param("visibleUnitIds") List<String> visibleUnitIds,
                                          @Param("viewId") String viewId,
                                          @Param("asOf") Instant asOf,
                                          @Param("asKnownAt") Instant asKnownAt);

    /** 规则起点在指定视图下的 ltree 路径（只读 authz 快照）。 */
    String selectRuleRootPath(@Param("tenantId") String tenantId,
                              @Param("viewId") String viewId,
                              @Param("orgUnitId") String orgUnitId,
                              @Param("at") Instant at);

    /**
     * 规则求值：子树 / 前 N 层。{@code depth == null} 取整棵子树。
     * 只读 {@code authz_org_path_snapshot}，不跨 schema。
     */
    List<String> selectRuleSubtreeOrgUnitIds(@Param("tenantId") String tenantId,
                                             @Param("viewId") String viewId,
                                             @Param("path") String path,
                                             @Param("depth") Integer depth,
                                             @Param("at") Instant at);

    /** 物化时批量取隔离单元（一次 IN 查询，不是 N+1）。 */
    List<OrgIsolationRow> selectOrgIsolationUnits(@Param("tenantId") String tenantId,
                                                 @Param("orgUnitIds") List<String> orgUnitIds);
}
