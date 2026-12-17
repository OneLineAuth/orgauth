package com.orgauth.org.app;

import com.orgauth.common.outbox.OutboxEventWriter;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.contract.org.OrgHierarchySnapshotEvent;
import com.orgauth.contract.org.OrgHierarchySnapshotRow;
import com.orgauth.org.domain.OrgHierarchy;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 组织层级快照事件发布（TD-007 快照发布）：只写 outbox，不切 authz 读路径。
 *
 * <p>必须在 org 的业务事务内调用；业务回滚时事件一起回滚。</p>
 */
@Component
public class OrgHierarchySnapshotPublisher {

    public static final String EVENT_TYPE = "ORG_HIERARCHY_SNAPSHOT";

    private final OutboxEventWriter writer;

    public OrgHierarchySnapshotPublisher(OutboxEventWriter writer) {
        this.writer = writer;
    }

    public void publishCreated(OrgHierarchy saved) {
        publish(saved, List.of(toRow(saved)));
    }

    public void publishChanged(OrgHierarchy closed, OrgHierarchy saved) {
        publish(saved, List.of(toRow(closed), toRow(saved)));
    }

    private void publish(OrgHierarchy aggregate, List<OrgHierarchySnapshotRow> rows) {
        int version = aggregate.getVersionNo();
        writer.publish(aggregate.getId(), EVENT_TYPE, version,
                new OrgHierarchySnapshotEvent(version, new ArrayList<>(rows)));
    }

    /** 供内部快照回填复用：实体 → 事件行契约。 */
    public static OrgHierarchySnapshotRow toRow(OrgHierarchy h) {
        return new OrgHierarchySnapshotRow(
                h.getVersionNo(),
                h.getId(),
                h.getViewId(),
                h.getParentId(),
                h.getChildId(),
                h.getPath(),
                h.getDepth(),
                String.valueOf(h.getRecordStatus()),
                format(h.getValidFrom()),
                format(h.getValidTo()),
                format(h.getTransactionFrom()),
                format(h.getTransactionTo()));
    }

    private static String format(Instant instant) {
        if (instant == null) {
            return null;
        }
        return TemporalConstants.isInfinity(instant) ? "infinity" : instant.toString();
    }
}
