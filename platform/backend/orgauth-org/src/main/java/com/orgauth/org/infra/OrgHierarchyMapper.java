package com.orgauth.org.infra;

import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.org.domain.OrgHierarchy;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;

/**
 * 组织层级的时态 SQL 接口（实现见 {@code mapper/OrgHierarchyMapper.xml}）。
 */
@Mapper
public interface OrgHierarchyMapper {

    OrgHierarchy selectOne(@Param("tenantId") String tenantId,
                           @Param("hierarchyId") String hierarchyId,
                           @Param("query") TemporalQuery query);

    int insertVersion(OrgHierarchy row);

    int casCloseCurrent(@Param("tenantId") String tenantId,
                        @Param("hierarchyId") String hierarchyId,
                        @Param("expectedVersionNo") int expectedVersionNo,
                        @Param("closingValidTo") Instant closingValidTo,
                        @Param("transactionNow") Instant transactionNow,
                        @Param("actorId") String actorId);

    /** 某节点在当前视图下的层级行（取当前认知 + 当前 valid 窗口）。 */
    OrgHierarchy selectCurrentByChild(@Param("tenantId") String tenantId,
                                      @Param("viewId") String viewId,
                                      @Param("childId") String childId);

    /** 视图编码 → view_id；不存在返回 null。 */
    String selectViewIdByCode(@Param("tenantId") String tenantId,
                              @Param("viewCode") String viewCode);

    /**
     * 某节点在所有视图下的当前层级行。
     *
     * <p>MOVE 没有 view_code 入参（预览契约也是如此），所以执行前必须先确认节点只出现在一个视图里；
     * 出现多行时直接拒绝，而不是猜一个视图只搬一半。</p>
     */
    List<OrgHierarchy> selectCurrentByChildAllViews(@Param("tenantId") String tenantId,
                                                    @Param("childId") String childId);

    /**
     * 一棵当前子树（含自身），按 depth 升序。
     *
     * <p><b>顺序很重要</b>：祖先必须先于子孙处理。虽然新 path 可以一次性算出来，
     * 但实现上按 depth 升序能让"父的新 path 已就绪"成为可读的不变量，
     * 也避免有人后来改成"用父节点当前 path 拼子节点"时踩到旧值。</p>
     */
    List<OrgHierarchy> selectCurrentSubtree(@Param("tenantId") String tenantId,
                                            @Param("viewId") String viewId,
                                            @Param("path") String path);

    /** 某节点在某视图下的全部版本，version_no 降序（回滚时用它取"搬迁前的位置"）。 */
    List<OrgHierarchy> selectVersionsByChild(@Param("tenantId") String tenantId,
                                             @Param("viewId") String viewId,
                                             @Param("childId") String childId);

    /** 全量快照回填：按 hierarchy_id/version_no 稳定排序分页。 */
    List<OrgHierarchy> selectSnapshotPage(@Param("tenantId") String tenantId,
                                          @Param("offset") int offset,
                                          @Param("limit") int limit);

    long countAll(@Param("tenantId") String tenantId);

    /** TD-007 四步编排：org_view_definition 全量（视图是低频参考数据，不分页）。 */
    java.util.List<java.util.Map<String, Object>> selectViewSnapshot(@Param("tenantId") String tenantId);

    /**
     * 组织树（扁平节点列表）。
     *
     * @param viewId   视图
     * @param parentId 非空时只取该节点的直接下级；为空取整棵树
     * @param query    时间轴（决定 as_of / as_known_at）
     */
    List<OrgTreeNodeRow> selectTree(@Param("tenantId") String tenantId,
                                    @Param("viewId") String viewId,
                                    @Param("parentId") String parentId,
                                    @Param("keyword") String keyword,
                                    @Param("query") TemporalQuery query);
}
