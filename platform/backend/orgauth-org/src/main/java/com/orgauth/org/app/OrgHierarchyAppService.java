package com.orgauth.org.app;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.domain.OrgHierarchy;
import com.orgauth.org.infra.OrgHierarchyRepositoryImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * 组织层级应用服务：把节点挂到视图树上，并提供树查询。
 *
 * <p><b>path 与 depth 怎么来的</b>（ADR-009）：
 * 根节点 {@code path = childId, depth = 1}；非根节点 {@code path = 父.path + "." + childId, depth = 父.depth + 1}。
 * label 用 org_unit_id 而非 org_code，因为 ltree 不接受连字符。</p>
 *
 * <p><b>移动子树的 ltree 级联重写尚未实现</b>：那是变更引擎（Phase 2）的职责，
 * 需要"同事务闭合整棵子树的旧 path 行 + 插入新 path 行"。
 * 本切片只做"挂载"，避免把半成品的移动逻辑留在库里造成脏树。</p>
 */
@Service
public class OrgHierarchyAppService {

    private final OrgHierarchyRepositoryImpl repository;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final com.orgauth.common.audit.AuditTrail auditTrail;
    private final OrgHierarchySnapshotPublisher snapshotPublisher;

    public OrgHierarchyAppService(OrgHierarchyRepositoryImpl repository, IdGenerator idGenerator,
                                  ClockProvider clock,
                                  com.orgauth.common.audit.AuditTrail auditTrail,
                                  OrgHierarchySnapshotPublisher snapshotPublisher) {
        this.repository = repository;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.auditTrail = auditTrail;
        this.snapshotPublisher = snapshotPublisher;
    }

    /**
     * 把 {@code childId} 挂到 {@code parentId} 下（parentId 为空表示作为该视图的根节点）。
     */
    @Transactional
    public OrgTreeNodeView attach(String viewCode, String parentId, String childId, Instant effectiveFrom) {
        String viewId = repository.findViewIdByCode(viewCode);
        if (viewId == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "视图不存在或已停用：" + viewCode);
        }
        if (childId == null || childId.isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "child_id 不能为空");
        }
        if (childId.equals(parentId)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "节点不能以自己为父节点");
        }

        // uk_org_hierarchy_current：同一视图下一个节点只能有一个当前父节点
        OrgHierarchy existing = repository.findCurrentByChild(viewId, childId);
        if (existing != null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "该节点在当前视图下已有父节点（hierarchy_id=" + existing.getId()
                            + "）；移动请走变更引擎（Phase 2），不要重复挂载");
        }

        String path = childId;
        int depth = 1;
        if (parentId != null && !parentId.isBlank()) {
            OrgHierarchy parentRow = repository.findCurrentByChild(viewId, parentId);
            if (parentRow == null) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "父节点在该视图下不存在：" + parentId);
            }
            // 成环检测：父的 path 若以"本节点 id."开头，说明父在自己子树里
            if ((parentRow.getPath() + ".").startsWith(childId + ".")) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "不能把节点挂到自己的子孙下（会形成环）：parent=" + parentId);
            }
            path = parentRow.getPath() + "." + childId;
            depth = parentRow.getDepth() + 1;
        }

        OrgHierarchy relation = OrgHierarchy.create(
                idGenerator.nextId(), viewId, parentId, childId, path, depth);
        repository.insert(relation, effectiveFrom);
        snapshotPublisher.publishCreated(relation);
        auditTrail.record("ORG_HIERARCHY_ATTACH", "ORG_HIERARCHY", relation.getId(), null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "view_code", viewCode, "parent_id", parentId, "child_id", childId,
                        "path", path, "depth", depth));

        // 回读不影响正确性，但能让返回体带上 org_code/org_name（前端要用）
        return listTree(viewCode, parentId).stream()
                .filter(node -> node.orgUnitId().equals(childId))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("刚插入的层级行未出现在树查询中：" + childId));
    }

    /**
     * 组织树（扁平列表）。
     *
     * @param parentId 非空时只返回该节点的直接下级；为空返回整棵树
     */
    @Transactional(readOnly = true)
    public List<OrgTreeNodeView> listTree(String viewCode, String parentId) {
        return listTree(viewCode, parentId, null, null, null);
    }

    /**
     * 组织树（带时间轴与关键字筛选）。
     *
     * <p>2026-11-06 修复：树接口此前完全忽略 {@code as_of}，
     * 前端时光机拖到历史时点时，徽章写着"历史快照"但返回的是今天的数据。
     * 现在按三场景谓词取：只 as_of → 业务时点；as_of + as_known_at → 审计举证；都不传 → 当前。</p>
     *
     * <p>{@code keyword} 非空时返回<b>匹配节点 + 完整祖先链</b>：前端筛选“运行部”时，
     * 两个同名部门仍能通过各自父级路径区分。搜索在数据库侧只回传命中路径，
     * 不要求前端把万级树一次拉全。</p>
     */
    @Transactional(readOnly = true)
    public List<OrgTreeNodeView> listTree(String viewCode, String parentId, String keyword,
                                          Instant asOf, Instant asKnownAt) {
        String viewId = repository.findViewIdByCode(viewCode);
        if (viewId == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "视图不存在或已停用：" + viewCode);
        }
        TemporalQuery query = TemporalQuery.of(asOf, asKnownAt, clock.now());
        String kw = keyword == null ? null : keyword.trim();
        return repository.findTree(viewId, parentId, kw == null || kw.isEmpty() ? null : kw, query)
                .stream()
                .map(OrgTreeNodeView::of)
                .toList();
    }

    /** 兼容旧调用（带时间轴、无关键字）。 */
    @Transactional(readOnly = true)
    public List<OrgTreeNodeView> listTree(String viewCode, String parentId,
                                          Instant asOf, Instant asKnownAt) {
        return listTree(viewCode, parentId, null, asOf, asKnownAt);
    }
}
