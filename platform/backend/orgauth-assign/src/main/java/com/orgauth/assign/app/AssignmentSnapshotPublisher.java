package com.orgauth.assign.app;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.common.outbox.OutboxEventWriter;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.contract.assign.AssignmentSnapshotEvent;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 任职快照事件发布（TD-007 快照发布）：只写 outbox，不切 authz 读路径。
 *
 * <p>必须在 assign 的业务事务内调用；业务回滚时事件一起回滚。</p>
 */
@Component
public class AssignmentSnapshotPublisher {

    public static final String EVENT_TYPE = "ASSIGNMENT_SNAPSHOT";

    private final OutboxEventWriter writer;

    public AssignmentSnapshotPublisher(OutboxEventWriter writer) {
        this.writer = writer;
    }

    public void publishCreated(Assignment saved) {
        publish(saved, List.of(toRow(saved)));
    }

    public void publishChanged(Assignment closed, Assignment saved) {
        publish(saved, List.of(toRow(closed), toRow(saved)));
    }

    public void publishClosed(Assignment closed) {
        // 关闭 vN 是“第 N+1 个事件”，不能复用 vN 的 entity_version：
        // outbox 唯一索引是 (aggregate_id, event_type, entity_version)，
        // 复用会与创建 vN 的事件撞键，导致离职整单回滚。
        publish(closed, List.of(toRow(closed)), closed.getVersionNo() + 1);
    }

    private void publish(Assignment aggregate, List<AssignmentSnapshotRow> rows) {
        publish(aggregate, rows, aggregate.getVersionNo());
    }

    private void publish(Assignment aggregate, List<AssignmentSnapshotRow> rows, int eventVersion) {
        List<AssignmentSnapshotRow> copy = new ArrayList<>(rows);
        writer.publish(aggregate.getId(), EVENT_TYPE, eventVersion,
                new AssignmentSnapshotEvent(eventVersion, copy));
    }

    /**
     * 供内部快照回填复用：实体 → 事件行契约。
     *
     * <p>{@code legal_entity_id} 原样带出 {@code assignment.legal_entity_id}（可空）。
     * 这里<b>不做</b> {@code org_unit} 继承：assign 域不读 org 域的表（ADR-013）。
     * 继承口径由写入侧统一：快照消费者在为空时回退取 org_unit 当前行法人并物化，
     * DBA 一次性回填脚本按同一 {@code COALESCE(assignment.legal_entity_id, org_unit.legal_entity_id)}
     * 口径补齐（check 契约 v2.0 §2-P5）。
     */
    public static AssignmentSnapshotRow toRow(Assignment a) {
        return new AssignmentSnapshotRow(
                a.getVersionNo(),
                a.getId(),
                a.getPartyId(),
                a.getOrgUnitId(),
                Boolean.TRUE.equals(a.isPrimary()),
                String.valueOf(a.getAssignmentType()),
                a.getOrgNature(),
                String.valueOf(a.getRecordStatus()),
                format(a.getValidFrom()),
                format(a.getValidTo()),
                format(a.getTransactionFrom()),
                format(a.getTransactionTo()),
                a.getLegalEntityId(),
                a.getPositionId());
    }

    private static String format(Instant instant) {
        if (instant == null) {
            return null;
        }
        return TemporalConstants.isInfinity(instant) ? "infinity" : instant.toString();
    }
}
