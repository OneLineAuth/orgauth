package com.orgauth.contract.assign;

/**
 * 任职快照的一行版本（双时态四列原样带过去）。
 *
 * <p>{@code legalEntityId} 是 V24 新增的法人数据位：值为
 * {@code assignment.legal_entity_id}（为空才由写入侧/回填侧继承
 * {@code org_unit.legal_entity_id}，口径见 check 契约 v2.0 §2-P5）。
 * 追加在末尾而不是插在中间：事件是老版本消费者也要能反序列化的 wire 结构，
 * 追加字段对旧消费者是"未知字段忽略"，插中间会让按位置构造/断言的调用方静默错位。
 */
public record AssignmentSnapshotRow(
        int versionNo,
        String assignmentId,
        String partyId,
        String orgUnitId,
        boolean isPrimary,
        String assignmentType,
        String orgNature,
        String recordStatus,
        String validFrom,
        String validTo,
        String transactionFrom,
        String transactionTo,
        String legalEntityId,
        /**
         * ADR-019：任职的岗位ID（可空）。追加在末尾，理由同 legalEntityId：
         * 事件是 wire 结构，追加字段对旧消费者是"未知字段忽略"。
         */
        String positionId
) {
}
