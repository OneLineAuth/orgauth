package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.orgauth.authz.infra.AuthzSnapshotMapper;
import com.orgauth.authz.infra.AuthzSnapshotMapper.OutboxRow;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * TD-007 快照消费：消费一个 assignment 事件，upsert 两行 + 水位 + ACK。
 * 重点验证 JSON 契约（snake_case、infinity 字符串）能正确落到 Mapper 参数。
 */
@ExtendWith(MockitoExtension.class)
class AuthzSnapshotConsumerTxTest {

    @Mock
    private AuthzSnapshotMapper mapper;
    @Mock
    private AuthzSnapshotFailureWriter failureWriter;

    private AuthzSnapshotConsumerTx tx;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        tx = new AuthzSnapshotConsumerTx(mapper, objectMapper, failureWriter,
                new ClockProvider(), 100);
    }

    @Test
    @DisplayName("assignment 事件：两行 upsert + 水位 + ACK")
    void consumesAssignmentEvent() {
        OutboxRow row = row("M-1", "A-1", "ASSIGNMENT_SNAPSHOT", payload());
        when(mapper.selectPending("T1", 100)).thenReturn(List.of(row));

        int applied = tx.consume("T1");

        assertThat(applied).isEqualTo(1);
        verify(mapper, times(2)).upsertAssignment(
                eq("T1"), eq("A-1"), anyInt(), anyString(), anyString(), nullable(String.class),
                nullable(String.class),
                anyBoolean(), anyString(), anyString(), anyString(), any(), any(), any(), any(),
                eq("M-1"));
        verify(mapper).upsertWatermark(eq("T1"), eq("ASSIGNMENT"), eq("M-1"), any());
        verify(mapper).markAcked("T1", "M-1");
        verifyNoInteractions(failureWriter);
    }

    @Test
    @DisplayName("V24 消费端：legal_entity_id 必须按 payload 落列（有值/为空各一行）")
    void writesLegalEntityIdFromPayload() {
        OutboxRow row = row("M-3", "A-1", "ASSIGNMENT_SNAPSHOT", payload());
        when(mapper.selectPending("T1", 100)).thenReturn(List.of(row));

        tx.consume("T1");

        // v1 行带法人 → 落列；v2 行没有该键 → 落 NULL（未采集，不是"无限制"）
        verify(mapper).upsertAssignment(
                eq("T1"), eq("A-1"), eq(1), eq("P-1"), eq("OU-A"), eq("LE-1"),
                isNull(), eq(true), eq("PRIMARY"), eq("EMPLOYMENT"), eq("SUPERSEDED"),
                any(), any(), any(), any(), eq("M-3"));
        verify(mapper).upsertAssignment(
                eq("T1"), eq("A-1"), eq(2), eq("P-1"), eq("OU-B"), isNull(),
                isNull(), eq(true), eq("PRIMARY"), eq("EMPLOYMENT"), eq("ACTIVE"),
                any(), any(), any(), any(), eq("M-3"));
    }

    @Test
    @DisplayName("V24 增量继承：assignment 法人为空时回退取 org_unit 当前行法人并落列")
    void inheritsOrgUnitLegalEntityWhenAssignmentLegalEntityIsBlank() {
        OutboxRow row = row("M-4", "A-1", "ASSIGNMENT_SNAPSHOT", payload());
        when(mapper.selectPending("T1", 100)).thenReturn(List.of(row));
        // v2 行的 legal_entity_id 缺省；同租户 OU-B 的当前行法人为 LE-ORG。
        when(mapper.selectCurrentOrgUnitLegalEntity("T1", "OU-B")).thenReturn("LE-ORG");

        tx.consume("T1");

        // 空值行必须继承 org 法人后落列，避免新任职快照永远为空。
        verify(mapper).upsertAssignment(
                eq("T1"), eq("A-1"), eq(2), eq("P-1"), eq("OU-B"), eq("LE-ORG"),
                isNull(), eq(true), eq("PRIMARY"), eq("EMPLOYMENT"), eq("ACTIVE"),
                any(), any(), any(), any(), eq("M-4"));
        // 已有非空法人（v1 行 LE-1）不触发回退查询，避免无谓跨 schema 读。
        verify(mapper, never()).selectCurrentOrgUnitLegalEntity("T1", "OU-A");
    }

    @Test
    @DisplayName("V35/ADR-019：payload 的 position_id 必须落到快照列（防 V24 legal_entity_id 同类漏列）")
    void writesPositionIdFromPayload() {
        OutboxRow row = row("M-5", "A-1", "ASSIGNMENT_SNAPSHOT", payloadWithPosition());
        when(mapper.selectPending("T1", 100)).thenReturn(List.of(row));

        tx.consume("T1");

        verify(mapper).upsertAssignment(
                eq("T1"), eq("A-1"), eq(1), eq("P-1"), eq("OU-1"), nullable(String.class),
                eq("190000000000000001"), eq(true), eq("PRIMARY"), eq("EMPLOYMENT"), eq("ACTIVE"),
                any(), any(), any(), any(), eq("M-5"));
    }

    @Test
    @DisplayName("坏 payload：不 ACK，交给失败标记重试")
    void badPayloadMarksRetry() {
        OutboxRow row = row("M-2", "A-1", "ASSIGNMENT_SNAPSHOT", "{not-json");
        when(mapper.selectPending("T1", 100)).thenReturn(List.of(row));

        int applied = tx.consume("T1");

        assertThat(applied).isZero();
        verify(mapper, never()).markAcked(anyString(), anyString());
        verify(failureWriter).markFailed("T1", "M-2", 1, false);
    }

    @Test
    @DisplayName("infinity 还原成内存哨兵，普通时间按 ISO 解析")
    void parsesInfinity() {
        assertThat(AuthzSnapshotConsumerTx.instant("infinity"))
                .isEqualTo(TemporalConstants.INFINITY);
        assertThat(AuthzSnapshotConsumerTx.instant("2026-11-10T00:00:00Z"))
                .isEqualTo(Instant.parse("2026-11-10T00:00:00Z"));
    }

    private static OutboxRow row(String messageId, String aggregateId,
                                 String eventType, String payload) {
        OutboxRow row = new OutboxRow();
        row.setMessageId(messageId);
        row.setAggregateId(aggregateId);
        row.setEventType(eventType);
        row.setPayload(payload);
        row.setCreatedAt(Instant.parse("2026-11-10T08:00:00Z"));
        row.setRetryCount(0);
        return row;
    }

    private static String payloadWithPosition() {
        return """
                {
                  "entity_version": 1,
                  "rows": [
                    {
                      "version_no": 1,
                      "assignment_id": "A-1",
                      "party_id": "P-1",
                      "org_unit_id": "OU-1",
                      "position_id": "190000000000000001",
                      "is_primary": true,
                      "assignment_type": "PRIMARY",
                      "org_nature": "EMPLOYMENT",
                      "record_status": "ACTIVE",
                      "valid_from": "2026-01-01T00:00:00Z",
                      "valid_to": "infinity",
                      "transaction_from": "2026-01-01T00:00:00Z",
                      "transaction_to": "infinity"
                    }
                  ]
                }
                """;
    }

    private static String payload() {
        return """
                {
                  "entity_version": 2,
                  "rows": [
                    {
                      "version_no": 1,
                      "assignment_id": "A-1",
                      "party_id": "P-1",
                      "org_unit_id": "OU-A",
                      "is_primary": true,
                      "assignment_type": "PRIMARY",
                      "org_nature": "EMPLOYMENT",
                      "record_status": "SUPERSEDED",
                      "valid_from": "2026-01-01T00:00:00Z",
                      "valid_to": "2026-11-10T00:00:00Z",
                      "transaction_from": "2026-01-01T00:00:00Z",
                      "transaction_to": "2026-11-10T08:00:00Z",
                      "legal_entity_id": "LE-1"
                    },
                    {
                      "version_no": 2,
                      "assignment_id": "A-1",
                      "party_id": "P-1",
                      "org_unit_id": "OU-B",
                      "is_primary": true,
                      "assignment_type": "PRIMARY",
                      "org_nature": "EMPLOYMENT",
                      "record_status": "ACTIVE",
                      "valid_from": "2026-11-10T00:00:00Z",
                      "valid_to": "infinity",
                      "transaction_from": "2026-11-10T08:00:00Z",
                      "transaction_to": "infinity"
                    }
                  ]
                }
                """;
    }
}
