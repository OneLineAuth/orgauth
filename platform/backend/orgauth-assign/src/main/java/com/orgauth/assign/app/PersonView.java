package com.orgauth.assign.app;

/** 人员档案视图（app 层 DTO，避免 api 直接依赖 infra 行对象）。 */
public record PersonView(
        String partyId,
        String partyCode,
        String name,
        boolean active,
        String primaryAssignmentId,
        String primaryOrgUnitId,
        /** 主部门名称（ADR-013 R13 管理侧只读）；取不到为 null，前端回退显示 id。 */
        String primaryOrgUnitName,
        String primaryAssignmentType,
        /** ADR-019：当前主职岗位 ID（可空 = 无岗位授权来源）。 */
        String primaryPositionId,
        /** 岗位名称（仅展示；判定只认 position_id）。 */
        String primaryPositionName,
        /** 当前有效任职条数（含兼职；空岗位也算一条）。列名「当前任职」用这个值。 */
        int activeAssignmentCount,
        /** 全部已开始的任职条数（含已结束，按 assignment 去重）。任职历史弹窗「共 N 条」用这个值。 */
        int assignmentHistoryCount
) {
}
