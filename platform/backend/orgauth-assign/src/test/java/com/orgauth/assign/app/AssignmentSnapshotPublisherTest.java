package com.orgauth.assign.app;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.assign.domain.AssignmentType;
import com.orgauth.common.outbox.OutboxEventWriter;
import com.orgauth.common.temporal.RecordStatus;
import com.orgauth.contract.assign.AssignmentSnapshotEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

/**
 * TD-007 快照发布：快照事件 payload 契约。
 *
 * <p>重点：closeAndInsert 必须把<b>旧行闭合 + 新行</b>一起发出；时间哨兵写成
 * {@code "infinity"}，不能把 {@code Instant.MAX} 原样塞给下游（PG 不接受那个年份）。</p>
 */
@ExtendWith(MockitoExtension.class)
class AssignmentSnapshotPublisherTest {

    @Mock
    private OutboxEventWriter writer;

    private AssignmentSnapshotPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new AssignmentSnapshotPublisher(writer);
    }

    @Test
    @DisplayName("改岗事件：rows 含旧行闭合 + 新行；infinity 用字符串哨兵")
    void publishChangedIncludesClosedAndNewRows() {
        Assignment closed = assignment("A-1", "OU-A");
        closed.setVersionNo(1);
        closed.setRecordStatus(RecordStatus.SUPERSEDED);
        closed.setValidTo(Instant.parse("2026-11-10T00:00:00Z"));
        closed.setTransactionTo(Instant.parse("2026-11-10T08:00:00Z"));

        Assignment saved = assignment("A-1", "OU-B");
        saved.setVersionNo(2);
        saved.setRecordStatus(RecordStatus.ACTIVE);

        publisher.publishChanged(closed, saved);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(writer).publish(eq("A-1"), eq("ASSIGNMENT_SNAPSHOT"), eq(2), payload.capture());

        AssignmentSnapshotEvent event = (AssignmentSnapshotEvent) payload.getValue();
        assertThat(event.entityVersion()).isEqualTo(2);
        assertThat(event.rows()).hasSize(2);

        assertThat(event.rows().get(0).versionNo()).isEqualTo(1);
        assertThat(event.rows().get(0).orgUnitId()).isEqualTo("OU-A");
        assertThat(event.rows().get(0).recordStatus()).isEqualTo("SUPERSEDED");
        assertThat(event.rows().get(0).transactionTo()).isEqualTo("2026-11-10T08:00:00Z");

        assertThat(event.rows().get(1).versionNo()).isEqualTo(2);
        assertThat(event.rows().get(1).orgUnitId()).isEqualTo("OU-B");
        assertThat(event.rows().get(1).validTo()).isEqualTo("infinity");
        assertThat(event.rows().get(1).transactionTo()).isEqualTo("infinity");
    }

    @Test
    @DisplayName("关闭事件用 N+1 作为 entity_version，避免与创建事件撞 outbox 唯一键")
    void publishClosedUsesNextEventVersion() {
        Assignment closed = assignment("A-2", "OU-A");
        closed.setVersionNo(1);
        closed.setRecordStatus(RecordStatus.SUPERSEDED);
        closed.setTransactionTo(Instant.parse("2026-11-10T08:00:00Z"));

        publisher.publishClosed(closed);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(writer).publish(eq("A-2"), eq("ASSIGNMENT_SNAPSHOT"), eq(2), payload.capture());
        AssignmentSnapshotEvent event = (AssignmentSnapshotEvent) payload.getValue();
        assertThat(event.entityVersion()).isEqualTo(2);
        assertThat(event.rows()).hasSize(1);
        assertThat(event.rows().get(0).recordStatus()).isEqualTo("SUPERSEDED");
    }

    @Test
    @DisplayName("V24 写入侧：事件行带 legal_entity_id（assign 不做 org 继承，原样带出）")
    void publishCarriesLegalEntityId() {
        Assignment saved = Assignment.create("A-3", "P-1", "OU-A", null, "EMPLOYMENT", "LE-1",
                true, AssignmentType.PRIMARY);
        saved.setVersionNo(1);
        saved.setRecordStatus(RecordStatus.ACTIVE);

        publisher.publishCreated(saved);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(writer).publish(eq("A-3"), eq("ASSIGNMENT_SNAPSHOT"), eq(1), payload.capture());
        AssignmentSnapshotEvent event = (AssignmentSnapshotEvent) payload.getValue();
        assertThat(event.rows().get(0).legalEntityId())
                .as("消费端靠这个字段落 V24 的列；丢了它线上该列恒 NULL")
                .isEqualTo("LE-1");
    }

    private static Assignment assignment(String id, String orgUnitId) {
        return Assignment.create(id, "P-1", orgUnitId, null, "EMPLOYMENT", null,
                true, AssignmentType.PRIMARY);
    }
}
