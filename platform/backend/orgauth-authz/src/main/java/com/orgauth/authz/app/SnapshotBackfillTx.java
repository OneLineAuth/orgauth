package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzSnapshotMapper;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import com.orgauth.contract.org.OrgHierarchySnapshotRow;
import com.orgauth.contract.org.OrgViewSnapshotRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 回填的分页事务体：一页一事务，HTTP 取数在事务外。
 *
 * <p>sourceMessageId 传 null：回填行不是由某条 outbox 事件产生的，
 * 对外可明确区分"事件投影"与"历史回填"。</p>
 */
@Service
public class SnapshotBackfillTx {

    private final AuthzSnapshotMapper mapper;

    public SnapshotBackfillTx(AuthzSnapshotMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional
    public int applyAssignments(String tenantId, List<AssignmentSnapshotRow> rows) {
        for (AssignmentSnapshotRow r : rows) {
            mapper.upsertAssignment(tenantId, r.assignmentId(), r.versionNo(), r.partyId(), r.orgUnitId(),
                    r.legalEntityId(), r.positionId(), r.isPrimary(), r.assignmentType(),
                    r.orgNature(), r.recordStatus(),
                    AuthzSnapshotConsumerTx.instant(r.validFrom()),
                    AuthzSnapshotConsumerTx.instant(r.validTo()),
                    AuthzSnapshotConsumerTx.instant(r.transactionFrom()),
                    AuthzSnapshotConsumerTx.instant(r.transactionTo()), null);
        }
        return rows.size();
    }

    @Transactional
    public int applyOrgPaths(String tenantId, List<OrgHierarchySnapshotRow> rows) {
        for (OrgHierarchySnapshotRow r : rows) {
            mapper.upsertOrgPath(tenantId, r.hierarchyId(), r.versionNo(), r.viewId(), r.parentId(),
                    r.childId(), r.path(), r.depth(), r.recordStatus(),
                    AuthzSnapshotConsumerTx.instant(r.validFrom()),
                    AuthzSnapshotConsumerTx.instant(r.validTo()),
                    AuthzSnapshotConsumerTx.instant(r.transactionFrom()),
                    AuthzSnapshotConsumerTx.instant(r.transactionTo()), null);
        }
        return rows.size();
    }

    /**
     * 对账计数必须在事务内：RLS 的 app.current_tenant 由切面在 @Transactional 方法前设置，
     * 在事务外直接 count 会拿到 0（2026-11-10 实测：回填成功却被误判不完整）。
     */
    @Transactional(readOnly = true)
    public long countAssignmentSnapshot(String tenantId) {
        return mapper.countAssignmentSnapshot(tenantId);
    }

    @Transactional(readOnly = true)
    public long countOrgPathSnapshot(String tenantId) {
        return mapper.countOrgPathSnapshot(tenantId);
    }

    @Transactional
    public int applyViews(String tenantId, List<OrgViewSnapshotRow> views) {
        for (OrgViewSnapshotRow v : views) {
            mapper.upsertView(tenantId, v.viewId(), v.viewCode(), v.viewName(), v.isActive());
        }
        return views.size();
    }

    @Transactional(readOnly = true)
    public long countViewSnapshot(String tenantId) {
        return mapper.countViewSnapshot(tenantId);
    }
}
