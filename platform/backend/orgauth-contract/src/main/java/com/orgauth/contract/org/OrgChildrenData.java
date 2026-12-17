package com.orgauth.contract.org;

/**
 * 撤销被下级部门阻断时，{@code TS-ORG-1003} 的响应 {@code data}（契约 §0.3）。
 *
 * <p>与 {@link OrgActiveAssignmentData} 分开而不是合并成一个"阻断"对象：
 * 两个业务码对应两种完全不同的处理动作（先迁人 / 先处理下级），
 * 前端按 code 分支时，data 的字段名必须各自稳定。</p>
 */
public record OrgChildrenData(
        /** 当前直接下级部门数 */
        int childCount
) {
}
