package com.orgauth.org.app;

import com.orgauth.contract.common.SnapshotPage;
import com.orgauth.contract.org.OrgHierarchySnapshotRow;
import com.orgauth.contract.org.OrgUnitNameRow;
import com.orgauth.contract.org.OrgViewSnapshotRow;
import com.orgauth.org.infra.OrgHierarchyMapper;
import com.orgauth.org.infra.OrgUnitMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 内部全量 org_hierarchy 快照分页（TD-007 快照回填 回填用）。
 *
 * <p>只读；租户上下文由 Controller 在进入本方法前设置。</p>
 */
@Service
public class OrgSnapshotQueryService {

    private static final int MAX_PAGE_SIZE = 500;
    /** 名称查询单次上限：集合成员一般几十个，给一个安全上限避免 SQL IN 过长。 */
    private static final int MAX_NAME_IDS = 500;

    private final OrgHierarchyMapper mapper;
    private final OrgUnitMapper orgUnitMapper;

    public OrgSnapshotQueryService(OrgHierarchyMapper mapper, OrgUnitMapper orgUnitMapper) {
        this.mapper = mapper;
        this.orgUnitMapper = orgUnitMapper;
    }

    @Transactional(readOnly = true)
    public SnapshotPage<OrgHierarchySnapshotRow> page(String tenantId, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));
        long total = mapper.countAll(tenantId);
        var rows = mapper.selectSnapshotPage(tenantId, safePage * safeSize, safeSize)
                .stream()
                .map(OrgHierarchySnapshotPublisher::toRow)
                .toList();
        return new SnapshotPage<>(rows, total, safePage, safeSize);
    }

    @Transactional(readOnly = true)
    public List<OrgViewSnapshotRow> views(String tenantId) {
        return mapper.selectViewSnapshot(tenantId).stream()
                .map(OrgSnapshotQueryService::viewRow)
                .toList();
    }

    /**
     * 批量取组织名称（id → name），供 authz 的集合展开补 {@code org_unit_name}。
     *
     * <p>空列表直接返回空（不查库）；结果按 tenant 隔离，找不到的 id 不出现——
     * 调用方必须容忍"部分 id 没有名称"，不能因此当成错误。</p>
     */
    @Transactional(readOnly = true)
    public List<OrgUnitNameRow> names(String tenantId, List<String> orgUnitIds) {
        if (orgUnitIds == null || orgUnitIds.isEmpty()) return List.of();
        List<String> ids = new ArrayList<>(orgUnitIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .distinct()
                .limit(MAX_NAME_IDS)
                .toList());
        if (ids.isEmpty()) return List.of();
        return orgUnitMapper.selectCurrentNames(tenantId, ids).stream()
                .map(row -> new OrgUnitNameRow(
                        String.valueOf(row.get("orgUnitId")),
                        String.valueOf(row.get("orgName"))))
                .toList();
    }

    private static OrgViewSnapshotRow viewRow(Map<String, Object> row) {
        return new OrgViewSnapshotRow(
                String.valueOf(row.get("viewId")),
                String.valueOf(row.get("viewCode")),
                String.valueOf(row.get("viewName")),
                Boolean.TRUE.equals(row.get("isActive")));
    }
}
