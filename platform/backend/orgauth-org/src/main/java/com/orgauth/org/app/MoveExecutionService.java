package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.WriteActor;
import com.orgauth.common.temporal.WriteActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.domain.OrgHierarchy;
import com.orgauth.org.infra.ChangePreviewMapper;
import com.orgauth.org.infra.OrgHierarchyMapper;
import com.orgauth.org.infra.OrgHierarchyRepositoryImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * MOVE 执行的唯一落点：整棵子树的 ltree path / depth 重写。
 *
 * <p><b>为什么单独一个类而不是塞进 {@link ChangeExecuteService}</b>：
 * 搬迁的核心风险是"多行重写只成功一部分"，这段逻辑需要能被单独阅读、单独测；
 * 工单状态机与它无关。回滚也要复用同一段重写，不能写第二份。</p>
 *
 * <p><b>三条不可违反的规则：</b></p>
 * <ol>
 *   <li><b>不原地 UPDATE</b>：每一行都走 {@code closeAndInsert}，旧版本保留旧 path，
 *       新版本写新 path。这样历史时点仍能查回原位置（T8 的断言）。</li>
 *   <li><b>不猜视图</b>：节点出现在多个视图时直接拒绝。猜一个视图只搬一半，
 *       比报错危险得多。</li>
 *   <li><b>失败即整体回滚</b>：本类不吞异常，调用方（变更执行器）的事务会回滚所有行。</li>
 * </ol>
 */
@Service
public class MoveExecutionService {

    private static final Logger log = LoggerFactory.getLogger(MoveExecutionService.class);

    private final OrgHierarchyMapper hierarchyMapper;
    private final OrgHierarchyRepositoryImpl repository;
    private final ChangePreviewMapper previewMapper;
    private final AuditTrail auditTrail;
    private final OrgHierarchySnapshotPublisher snapshotPublisher;

    public MoveExecutionService(OrgHierarchyMapper hierarchyMapper,
                                OrgHierarchyRepositoryImpl repository,
                                ChangePreviewMapper previewMapper,
                                AuditTrail auditTrail,
                                OrgHierarchySnapshotPublisher snapshotPublisher) {
        this.hierarchyMapper = hierarchyMapper;
        this.repository = repository;
        this.previewMapper = previewMapper;
        this.auditTrail = auditTrail;
        this.snapshotPublisher = snapshotPublisher;
    }

    /**
     * 把 {@code movedId} 及其整棵子树挂到 {@code newParentId} 下。
     *
     * <p>显式开事务：即使将来有人绕过变更执行器直接调用本方法，多行重写也必须原子。
     * 从 {@link ChangeExecuteService} 调用时会加入外层事务，不会产生嵌套提交。</p>
     */
    @Transactional
    public int move(String movedId, String newParentId, Instant effectiveFrom, String changeId) {
        if (newParentId == null || newParentId.isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "MOVE 必须指定新的父部门");
        }
        OrgHierarchy moved = requireSingleViewNode(movedId);
        return applyMove(moved, newParentId, effectiveFrom, changeId, "ORG_HIERARCHY_MOVE");
    }

    /**
     * 回滚一次搬迁：把节点搬回"上一版本记录的位置"。
     *
     * <p><b>为什么不是从 org_change_mapping 反推</b>：映射只记录了"搬去哪"（source=节点, target=新父），
     * 没有记录"从哪来"。而双时态版本链天然保留了搬迁前的 parent_id —— 上一版本就是答案。
     * 这也顺带保证：同一节点连续搬多次后，回滚每次都回到上一次的位置，而不是最初的位置。</p>
     */
    @Transactional
    public int moveBackByHistory(String movedId, Instant effectiveFrom, String changeId) {
        OrgHierarchy moved = requireSingleViewNode(movedId);
        List<OrgHierarchy> versions = hierarchyMapper.selectVersionsByChild(
                TenantContext.require(), moved.getViewId(), movedId);
        OrgHierarchy previous = versions.stream()
                .filter(row -> row.getVersionNo() < moved.getVersionNo())
                .findFirst()
                .orElseThrow(() -> new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "找不到搬迁前的版本，无法回滚：" + movedId + "（当前 version="
                                + moved.getVersionNo() + "）"));
        return applyMove(moved, previous.getParentId(), effectiveFrom, changeId,
                "ORG_HIERARCHY_MOVE_ROLLBACK");
    }

    /* ================================ 内部实现 ================================ */

    private OrgHierarchy requireSingleViewNode(String childId) {
        String tenantId = TenantContext.require();
        List<OrgHierarchy> rows = hierarchyMapper.selectCurrentByChildAllViews(tenantId, childId);
        if (rows.isEmpty()) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "组织节点没有当前层级行：" + childId);
        }
        if (rows.size() > 1) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "该组织节点同时存在于 " + rows.size() + " 个视图，MOVE V1 不支持跨视图搬迁；"
                            + "请先按视图拆分处理：" + childId);
        }
        return rows.get(0);
    }

    private int applyMove(OrgHierarchy moved, String newParentId, Instant effectiveFrom,
                          String changeId, String auditAction) {
        String tenantId = TenantContext.require();
        OrgHierarchy parent = null;
        if (newParentId != null) {
            parent = findParentInView(tenantId, moved.getViewId(), newParentId);
            assertNormal(newParentId, "新父部门");
        }
        assertNormal(moved.getChildId(), "被搬迁部门");

        if (Objects.equals(moved.getParentId(), newParentId)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "新父部门与当前父部门相同，不需要搬迁（决策 1：原地搬迁拒绝）");
        }
        if (newParentId != null && newParentId.equals(moved.getChildId())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "不能把节点搬到自己下面");
        }
        // R06：新父若在被搬迁节点的子树内，path 必然以 moved.path + "." 开头
        if (parent != null && (parent.getPath() + ".").startsWith(moved.getPath() + ".")) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "不能把节点搬到它自己的子孙下（R06 环检测）：parent=" + newParentId);
        }

        List<OrgHierarchy> subtree = hierarchyMapper.selectCurrentSubtree(
                tenantId, moved.getViewId(), moved.getPath());
        if (subtree.isEmpty()) {
            throw new IllegalStateException("子树查询为空，无法搬迁：" + moved.getPath());
        }

        String newMovedPath = parent == null ? moved.getChildId()
                : parent.getPath() + "." + moved.getChildId();
        int newMovedDepth = parent == null ? 1 : parent.getDepth() + 1;
        int depthDelta = newMovedDepth - moved.getDepth();

        int rewritten = 0;
        for (OrgHierarchy row : subtree) {
            String newPath;
            int newDepth;
            String newParent;
            if (row.getChildId().equals(moved.getChildId())) {
                newPath = newMovedPath;
                newDepth = newMovedDepth;
                newParent = newParentId;
            } else {
                String prefix = moved.getPath() + ".";
                if (!row.getPath().startsWith(prefix)) {
                    throw new IllegalStateException(
                            "子树行不在被搬迁路径下，拒绝猜测：" + row.getPath() + " / " + prefix);
                }
                // 只替换前缀，保留子孙自己的相对路径
                newPath = newMovedPath + row.getPath().substring(moved.getPath().length());
                newDepth = row.getDepth() + depthDelta;
                newParent = row.getParentId();
            }

            OrgHierarchy next = new OrgHierarchy();
            next.setId(row.getId());
            next.setViewId(row.getViewId());
            next.setParentId(newParent);
            next.setChildId(row.getChildId());
            next.setPath(newPath);
            next.setDepth(newDepth);
            // 提权为 SYSTEM_JOB：搬迁是变更工单执行器的系统动作，不是业务 API 顺手改树
            WriteActorContext.runAs(WriteActor.SYSTEM_JOB,
                    () -> repository.closeAndInsert(next, effectiveFrom));
            // TD-007：快照事件必须带"旧行闭合 + 新行"；closeAndInsert 内部加载并闭合当前行，
            // 调用方手里的 row 不会被改写，因此按版本号回读一次。
            OrgHierarchy closed = hierarchyMapper.selectVersionsByChild(
                            TenantContext.require(), row.getViewId(), row.getChildId()).stream()
                    .filter(v -> v.getVersionNo() == next.getVersionNo() - 1)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "搬迁后找不到旧版本，无法发布快照事件：" + row.getChildId()));
            snapshotPublisher.publishChanged(closed, next);
            rewritten++;
        }

        auditTrail.record(auditAction, "ORG_HIERARCHY", moved.getId(), null, null,
                AuditTrail.diff(
                        "change_id", changeId,
                        "view_id", moved.getViewId(),
                        "child_id", moved.getChildId(),
                        "old_parent_id", moved.getParentId(),
                        "new_parent_id", newParentId,
                        "old_path", moved.getPath(),
                        "new_path", newMovedPath,
                        "rewritten_nodes", rewritten));

        log.info("MOVE 完成 change_id={} child={} {} -> {}，重写 {} 个节点",
                changeId, moved.getChildId(), moved.getPath(), newMovedPath, rewritten);
        return rewritten;
    }

    private OrgHierarchy findParentInView(String tenantId, String viewId, String parentId) {
        List<OrgHierarchy> parents = hierarchyMapper.selectCurrentByChildAllViews(tenantId, parentId);
        for (OrgHierarchy row : parents) {
            if (viewId.equals(row.getViewId())) {
                return row;
            }
        }
        throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                "新父部门在该视图下不存在：" + parentId + "（view_id=" + viewId + "）");
    }

    private void assertNormal(String orgUnitId, String label) {
        Map<String, Object> unit = previewMapper.selectOrgUnit(TenantContext.require(), orgUnitId);
        if (unit == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    label + "不存在或当前无有效行：" + orgUnitId);
        }
        String lifecycle = String.valueOf(unit.get("lifecycleStatus"));
        if (!"NORMAL".equals(lifecycle)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    label + "当前为 " + lifecycle + "，只有 NORMAL 可以参与搬迁：" + orgUnitId);
        }
    }
}
