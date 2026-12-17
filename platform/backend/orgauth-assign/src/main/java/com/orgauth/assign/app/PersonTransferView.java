package com.orgauth.assign.app;

/**
 * 调岗结果视图。
 *
 * <p>不只返回"成功"：调用方需要知道旧任职是否真的被结束、新任职是哪一条，
 * 以及 authz 快照是否已同步。后者决定 {@code /check} 是否已经按新任职判定——
 * 如果同步失败却返回一个笼统的 ok，前端会把"权限还没变"当成"已经变了"。</p>
 */
public record PersonTransferView(
        PersonView person,
        String fromAssignmentId,
        String fromOrgUnitId,
        String toAssignmentId,
        String toOrgUnitId,
        String effectiveDate,
        boolean keepOldAssignment,
        boolean authzSnapshotSynced
) {

    public PersonTransferView withAuthzSnapshotSynced(boolean synced) {
        return new PersonTransferView(person, fromAssignmentId, fromOrgUnitId,
                toAssignmentId, toOrgUnitId, effectiveDate, keepOldAssignment, synced);
    }
}
