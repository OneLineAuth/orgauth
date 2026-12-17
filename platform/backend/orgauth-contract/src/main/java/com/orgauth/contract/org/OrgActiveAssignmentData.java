package com.orgauth.contract.org;

/**
 * 撤销被在职人员阻断时，{@code TS-ORG-1002} 的响应 {@code data}（契约 §0.3）。
 *
 * <p>只给 {@code active_count}，不给人员明细：契约冻结的是"有多少人"，明细可以通过
 * 变更预览或任职查询另行获取。把整份人员列表塞进错误体，会让一个 422 变成大响应，
 * 也会把人员信息暴露给只该看到计数的角色。</p>
 */
public record OrgActiveAssignmentData(
        /** 当前在该部门下的在职人数（主任职 + 兼任，按任职行计） */
        int activeCount
) {
}
