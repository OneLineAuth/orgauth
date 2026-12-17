package com.orgauth.org.app;

/**
 * 岗位影响预览（ADR-019 §D4 / R4）：保存授权或停用前必须能回答的三个数。
 *
 * <ul>
 *   <li>{@code inPostCount} 在岗 N 人：当前挂在岗位上的任职人数，是"配了角色可能生效"的上限；</li>
 *   <li>{@code crossUnitCount} 跨隔离单元 M 人：其中任职组织与岗位所属组织不在同一隔离单元的人；
 *       岗位本身<b>不提供穿透</b>，这部分人即使命中岗位授权，跨单元仍会被闸门拒绝（除非另有穿透授权）；</li>
 *   <li>{@code emptyPostCount} 空岗位 K 人：同组织下 {@code position_id} 为空的当前任职人数。
 *       空岗位 = 无岗位授权来源，不继承组织、不继承上级岗位、不猜同名文本（ADR-019 D5）。</li>
 * </ul>
 */
public record PositionImpactView(
        String positionId,
        String positionCode,
        String positionName,
        String orgUnitId,
        long inPostCount,
        long crossUnitCount,
        long emptyPostCount,
        long roleAssignmentCount
) {
}
