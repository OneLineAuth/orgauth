package com.orgauth.authz.app;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import com.orgauth.contract.common.SnapshotPage;
import com.orgauth.contract.org.OrgHierarchySnapshotRow;
import com.orgauth.contract.org.OrgViewSnapshotRow;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * TD-007 快照回填：按租户全量回填 authz 快照。
 *
 * <p>流程：分页调 assign/org 内部快照 API（事务外）→ 每页调一次事务体 upsert
 * → 源行数与快照行数对账。快照可能因消费者先行写入而多于源行，因此断言是
 * {@code snapshot >= source}；少于源行说明回填缺页，必须失败。</p>
 */
@Service
public class SnapshotBackfillService {

    private static final int PAGE_SIZE = 500;
    private static final int MAX_PAGES = 10_000;

    private final InternalSnapshotClient client;
    private final SnapshotBackfillTx tx;

    public SnapshotBackfillService(InternalSnapshotClient client, SnapshotBackfillTx tx) {
        this.client = client;
        this.tx = tx;
    }

    public Result backfill(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenant_id 不能为空");
        }
        TenantContext.set(tenantId);
        try {
            long assignmentSource = 0;
            long orgSource = 0;
            int assignmentPages = 0;
            int orgPages = 0;

            for (int page = 0; page < MAX_PAGES; page++) {
                SnapshotPage<AssignmentSnapshotRow> p = client.fetchAssignments(tenantId, page, PAGE_SIZE);
                if (page == 0) {
                    assignmentSource = p.total();
                }
                if (p.rows().isEmpty()) {
                    break;
                }
                tx.applyAssignments(tenantId, p.rows());
                assignmentPages++;
                if ((long) (page + 1) * PAGE_SIZE >= p.total()) {
                    break;
                }
            }

            for (int page = 0; page < MAX_PAGES; page++) {
                SnapshotPage<OrgHierarchySnapshotRow> p = client.fetchOrgPaths(tenantId, page, PAGE_SIZE);
                if (page == 0) {
                    orgSource = p.total();
                }
                if (p.rows().isEmpty()) {
                    break;
                }
                tx.applyOrgPaths(tenantId, p.rows());
                orgPages++;
                if ((long) (page + 1) * PAGE_SIZE >= p.total()) {
                    break;
                }
            }

            long assignmentSnapshot = tx.countAssignmentSnapshot(tenantId);
            long orgSnapshot = tx.countOrgPathSnapshot(tenantId);

            List<OrgViewSnapshotRow> views = client.fetchViews(tenantId);
            long viewSource = views.size();
            tx.applyViews(tenantId, views);
            long viewSnapshot = tx.countViewSnapshot(tenantId);

            if (assignmentSnapshot < assignmentSource) {
                throw new IllegalStateException(
                        "任职快照回填不完整：source=" + assignmentSource + " snapshot=" + assignmentSnapshot);
            }
            if (orgSnapshot < orgSource) {
                throw new IllegalStateException(
                        "组织层级快照回填不完整：source=" + orgSource + " snapshot=" + orgSnapshot);
            }
            if (viewSnapshot < viewSource) {
                throw new IllegalStateException(
                        "视图快照回填不完整：source=" + viewSource + " snapshot=" + viewSnapshot);
            }
            return new Result(tenantId, assignmentSource, assignmentSnapshot,
                    orgSource, orgSnapshot, viewSource, viewSnapshot, assignmentPages, orgPages);
        } finally {
            TenantContext.clear();
        }
    }

    public record Result(String tenantId,
                         long assignmentSourceTotal, long assignmentSnapshotTotal,
                         long orgSourceTotal, long orgSnapshotTotal,
                         long viewSourceTotal, long viewSnapshotTotal,
                         int assignmentPages, int orgPages) {
    }
}
