package com.orgauth.contract.org;

import java.util.List;

/**
 * 组织层级快照事件（TD-007）：org 在写事务里发到 outbox，authz 消费后写入
 * {@code authz_org_path_snapshot}。
 *
 * <p>与任职快照同理：closeAndInsert / MOVE 同时改旧行、插新行，rows 必须带旧行闭合。</p>
 */
public record OrgHierarchySnapshotEvent(
        int entityVersion,
        List<OrgHierarchySnapshotRow> rows
) {
}
