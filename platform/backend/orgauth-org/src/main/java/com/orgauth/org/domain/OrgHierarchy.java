package com.orgauth.org.domain;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.TemporalEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 组织层级关系（orgauth_org.org_hierarchy）—— 时态实体。
 *
 * <p><b>path 的 label 用 org_unit_id，不用 org_code（ADR-009）</b>：
 * PostgreSQL 的 ltree label 只允许 {@code [A-Za-z0-9_]}，连字符非法，
 * 而org_code 形如 {@code OU-DEMO-1}。冻结包原写的 {@code OU-A.OU-B} 在真实库上
 * 直接 `ltree syntax error`。因此 path 存 {@code id1.id2.id3}：
 * 雪花 ID 纯数字、唯一、稳定，不需要任何业务编码规则配合。</p>
 *
 * <p><b>为什么关系独立成表而不是 org_unit.parent_id</b>：
 * 一个节点在不同视图里可以有不同父节点（行政/管理/虚拟），
 * 父指针放节点上就等于把视图焊死在数据模型里。</p>
 */
public class OrgHierarchy extends TemporalEntity {

    private String viewId;
    private String parentId;
    private String childId;
    /** ltree 物化路径，label = org_unit_id。 */
    private String path;
    private int depth;

    public OrgHierarchy() {
    }

    public static OrgHierarchy create(String id, String viewId, String parentId, String childId,
                                      String path, int depth) {
        OrgHierarchy relation = new OrgHierarchy();
        relation.setId(id);
        relation.viewId = viewId;
        relation.parentId = parentId;
        relation.childId = childId;
        relation.path = path;
        relation.depth = depth;
        relation.assertInvariants();
        return relation;
    }

    public void assertInvariants() {
        if (viewId == null || viewId.isBlank()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "view_id 不能为空");
        }
        if (childId == null || childId.isBlank()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "child_id 不能为空");
        }
        if (path == null || path.isBlank()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "path 不能为空");
        }
        if (depth < 1) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "depth 必须 >= 1");
        }
        // 数据库有 ck_org_hierarchy_no_self，领域层先给一句人话
        if (parentId != null && parentId.equals(childId)) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "节点不能以自己为父节点");
        }
    }

    @Override
    public Map<String, Object> columnSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(super.columnSnapshot());
        snapshot.put("hierarchy_id", getId());
        snapshot.put("view_id", viewId);
        snapshot.put("parent_id", parentId);
        snapshot.put("child_id", childId);
        snapshot.put("path", path);
        snapshot.put("depth", depth);
        return snapshot;
    }

    public String getViewId() {
        return viewId;
    }

    public void setViewId(String viewId) {
        this.viewId = viewId;
    }

    public String getParentId() {
        return parentId;
    }

    public void setParentId(String parentId) {
        this.parentId = parentId;
    }

    public String getChildId() {
        return childId;
    }

    public void setChildId(String childId) {
        this.childId = childId;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public int getDepth() {
        return depth;
    }

    public void setDepth(int depth) {
        this.depth = depth;
    }
}
