package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzSnapshotMapper;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;

/**
 * 快照回填（TD-007 快照回填）必须与"事件消费"走同一条列口径。
 *
 * <p>评审 v1.1 #6：{@code legal_entity_id} 只在事件消费里补、回填里漏，会出现
 * "同一条任职，看它由事件写入还是由回填写入，{@code subject_context} 一个有法人一个没有"。
 * 所以这里锁死回填也把 {@code legal_entity_id} 原样传下去（NULL 表示未采集）。
 */
@ExtendWith(MockitoExtension.class)
class SnapshotBackfillTxTest {

    @Mock
    private AuthzSnapshotMapper mapper;

    @Test
    @DisplayName("回填任职快照：legal_entity_id 一并落列（含 NULL 值）")
    void applyAssignmentsPassesLegalEntityId() {
        SnapshotBackfillTx tx = new SnapshotBackfillTx(mapper);
        List<AssignmentSnapshotRow> rows = List.of(
                row(1, "LE-1"),
                row(2, null));

        assertThat(tx.applyAssignments("T-BF", rows)).isEqualTo(2);

        verify(mapper).upsertAssignment(eq("T-BF"), eq("A-1"), eq(1), eq("P-1"), eq("OU-1"),
                eq("LE-1"), isNull(), eq(true), eq("PRIMARY"), eq("EMPLOYMENT"), eq("ACTIVE"),
                any(), any(), any(), any(), isNull());
        // source_message_id 为空：回填行不是 outbox 事件投影，对账时据此区分
        verify(mapper).upsertAssignment(eq("T-BF"), eq("A-1"), eq(2), eq("P-1"), eq("OU-1"),
                isNull(), isNull(), eq(true), eq("PRIMARY"), eq("EMPLOYMENT"), eq("ACTIVE"),
                any(), any(), any(), any(), isNull());
    }

    private static AssignmentSnapshotRow row(int versionNo, String legalEntityId) {
        return new AssignmentSnapshotRow(versionNo, "A-1", "P-1", "OU-1", true, "PRIMARY",
                "EMPLOYMENT", "ACTIVE",
                "2026-01-01T00:00:00Z", "infinity", "2026-01-01T00:00:00Z", "infinity",
                legalEntityId, null);
    }
}
