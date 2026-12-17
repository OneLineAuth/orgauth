package com.orgauth.sdk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SDK 内置组织树快照。
 *
 * <p>ADR-009 约定 ltree 的 label 就是 org_unit_id，所以这里只需 parent_id 关系：
 * 从 {@code row_filter.value} 的最后一段取出目标 org_unit_id，再在本地做子树遍历。
 * 接入方不用自己解析 ltree，也不用建 org_id 索引。</p>
 */
public final class OrgSnapshot {

    private final String viewCode;
    private final Map<String, String> parentById;
    private final Map<String, List<String>> childrenById;

    private OrgSnapshot(String viewCode, Map<String, String> parentById,
                        Map<String, List<String>> childrenById) {
        this.viewCode = viewCode;
        this.parentById = parentById;
        this.childrenById = childrenById;
    }

    public static Builder builder(String viewCode) {
        return new Builder(viewCode);
    }

    public String getViewCode() {
        return viewCode;
    }

    public int size() {
        return parentById.size();
    }

    /**
     * 将 UNDER 的 ltree 路径展开成组织 ID 列表（含目标自身）。
     * 查不到目标返回空列表，由 RowFilterExpander 抛异常而不是静默放行。
     */
    public List<String> subtreeIds(String path) {
        if (path == null || path.isBlank()) return List.of();
        String[] labels = path.split("\\.");
        String root = labels[labels.length - 1];
        if (!parentById.containsKey(root)) return List.of();

        Set<String> out = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            String current = queue.remove(0);
            if (!out.add(current)) continue;
            queue.addAll(childrenById.getOrDefault(current, List.of()));
        }
        return List.copyOf(out);
    }

    public RowFilterExpander expander() {
        return new RowFilterExpander(this::subtreeIds);
    }

    public static final class Builder {

        private final String viewCode;
        private final Map<String, String> parentById = new LinkedHashMap<>();

        private Builder(String viewCode) {
            this.viewCode = viewCode;
        }

        public Builder node(String orgId, String parentId) {
            parentById.put(orgId, parentId);
            return this;
        }

        public OrgSnapshot build() {
            Map<String, String> parents = new LinkedHashMap<>(parentById);
            Map<String, List<String>> children = new HashMap<>();
            for (String id : parents.keySet()) children.put(id, new ArrayList<>());
            for (Map.Entry<String, String> e : parents.entrySet()) {
                if (e.getValue() != null) {
                    children.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
                }
            }
            return new OrgSnapshot(viewCode, Collections.unmodifiableMap(parents), children);
        }
    }
}
