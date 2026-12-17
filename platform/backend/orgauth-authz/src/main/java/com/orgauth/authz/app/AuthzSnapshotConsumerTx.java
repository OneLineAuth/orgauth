package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.AuthzSnapshotMapper;
import com.orgauth.authz.infra.AuthzSnapshotMapper.OutboxRow;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.assign.AssignmentSnapshotEvent;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import com.orgauth.contract.org.OrgHierarchySnapshotEvent;
import com.orgauth.contract.org.OrgHierarchySnapshotRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * 单租户、单事务消费一批快照事件。
 *
 * <p>只写 authz 快照，不切读路径；失败由 {@link AuthzSnapshotFailureWriter} 独立事务
 * 标记 retry/DEAD，主事务回滚半成品。</p>
 */
@Service
public class AuthzSnapshotConsumerTx {

    private static final Logger log = LoggerFactory.getLogger(AuthzSnapshotConsumerTx.class);
    private static final int MAX_RETRY = 5;
    private static final String STREAM_ASSIGNMENT = "ASSIGNMENT";
    private static final String STREAM_ORG_PATH = "ORG_PATH";

    private final AuthzSnapshotMapper mapper;
    private final ObjectMapper objectMapper;
    private final AuthzSnapshotFailureWriter failureWriter;
    private final ClockProvider clock;
    private final int batchSize;

    public AuthzSnapshotConsumerTx(AuthzSnapshotMapper mapper, ObjectMapper objectMapper,
                                   AuthzSnapshotFailureWriter failureWriter, ClockProvider clock,
                                   @Value("${orgauth.authz.snapshot.batch-size:100}") int batchSize) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
        this.failureWriter = failureWriter;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    @Transactional
    public int consume(String tenantId) {
        List<OutboxRow> rows = mapper.selectPending(tenantId, batchSize);
        int applied = 0;
        for (OutboxRow row : rows) {
            try {
                apply(tenantId, row);
                mapper.markAcked(tenantId, row.getMessageId());
                applied++;
            } catch (Exception e) {
                int retry = row.getRetryCount() + 1;
                boolean dead = retry >= MAX_RETRY;
                try {
                    failureWriter.markFailed(tenantId, row.getMessageId(), retry, dead);
                } catch (Exception markError) {
                    log.error("快照消费失败标记也失败 tenant={} message={}: {}",
                            tenantId, row.getMessageId(), markError.toString());
                }
                if (dead) {
                    log.error("快照事件进入 DEAD tenant={} message={} type={}: {}",
                            tenantId, row.getMessageId(), row.getEventType(), e.toString());
                } else {
                    log.warn("快照事件消费失败，将重试（{}）tenant={} message={} type={}: {}",
                            retry, tenantId, row.getMessageId(), row.getEventType(), e.toString());
                }
                // 同一批后续事件不再处理：若是数据库/连接问题，继续只会重复失败
                break;
            }
        }
        return applied;
    }

    private void apply(String tenantId, OutboxRow outbox) throws Exception {
        JsonNode root = objectMapper.readTree(outbox.getPayload());
        switch (outbox.getEventType()) {
            case "ASSIGNMENT_SNAPSHOT" -> {
                AssignmentSnapshotEvent event = objectMapper.treeToValue(root, AssignmentSnapshotEvent.class);
                if (event.rows() == null) {
                    throw new IllegalStateException("ASSIGNMENT_SNAPSHOT 缺少 rows");
                }
                for (AssignmentSnapshotRow r : event.rows()) {
                    // 契约 v2.0 §2-P5：assignment.legal_entity_id 为空时，
                    // 写入侧必须回退取该 org_unit 的法人（只取 valid_to/tx_to 均为 infinity 的当前行），
                    // 把继承结果物化进快照列。读路径因此不需要跨 schema 回源。
                    String legalEntityId = r.legalEntityId();
                    if (legalEntityId == null || legalEntityId.isBlank()) {
                        legalEntityId = mapper.selectCurrentOrgUnitLegalEntity(tenantId, r.orgUnitId());
                    }
                    mapper.upsertAssignment(tenantId, r.assignmentId(), r.versionNo(),
                            r.partyId(), r.orgUnitId(), legalEntityId,
                            // ADR-019 / V35：position_id 由既有 ASSIGNMENT 事件 payload 带出，
                            // 不新增事件流、不新增水位值；为空表示该任职无岗位授权来源。
                            r.positionId(), r.isPrimary(), r.assignmentType(),
                            r.orgNature(), r.recordStatus(),
                            instant(r.validFrom()), instant(r.validTo()),
                            instant(r.transactionFrom()), instant(r.transactionTo()),
                            outbox.getMessageId());
                }
                mapper.upsertWatermark(tenantId, STREAM_ASSIGNMENT,
                        outbox.getMessageId(), outbox.getCreatedAt());
            }
            case "ORG_HIERARCHY_SNAPSHOT" -> {
                OrgHierarchySnapshotEvent event =
                        objectMapper.treeToValue(root, OrgHierarchySnapshotEvent.class);
                if (event.rows() == null) {
                    throw new IllegalStateException("ORG_HIERARCHY_SNAPSHOT 缺少 rows");
                }
                for (OrgHierarchySnapshotRow r : event.rows()) {
                    mapper.upsertOrgPath(tenantId, r.hierarchyId(), r.versionNo(),
                            r.viewId(), r.parentId(), r.childId(), r.path(), r.depth(),
                            r.recordStatus(),
                            instant(r.validFrom()), instant(r.validTo()),
                            instant(r.transactionFrom()), instant(r.transactionTo()),
                            outbox.getMessageId());
                }
                mapper.upsertWatermark(tenantId, STREAM_ORG_PATH,
                        outbox.getMessageId(), outbox.getCreatedAt());
            }
            default -> throw new IllegalStateException("未知快照事件：" + outbox.getEventType());
        }
    }

    /**
     * 事件里用字符串 {@code "infinity"} 表示数据库哨兵；这里还原成 {@link TemporalConstants#INFINITY}，
     * 由 TemporalInstantTypeHandler 写回 {@code 'infinity'::timestamptz}。
     */
    static Instant instant(String value) {
        if (value == null) {
            throw new IllegalArgumentException("快照时间字段为空");
        }
        if ("infinity".equals(value)) {
            return TemporalConstants.INFINITY;
        }
        return Instant.parse(value);
    }
}
