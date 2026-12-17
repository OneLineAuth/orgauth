package com.orgauth.contract.org;

/**
 * 岗位停用被阻断时 409 响应里的 {@code data}（ADR-019 D9 / P1 阻断式停用）。
 *
 * <p>前端必须能直接读出"该岗位下有 N 人在岗，请先调岗再停用"里的 N，
 * 不能只显示"操作失败"；岗位授权条数同样返回，避免管理员先调岗、再被授权条数拦一次。</p>
 */
public record PositionBlockData(
        String positionId,
        int activeAssignmentCount,
        int roleAssignmentCount
) {
}
