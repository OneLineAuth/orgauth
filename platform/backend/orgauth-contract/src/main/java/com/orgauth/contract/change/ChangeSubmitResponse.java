package com.orgauth.contract.change;

/**
 * 提交变更响应（契约 §5）。
 *
 * <p>为什么同时返回 change_id 和 change_no：
 * <ul>
 *   <li>{@code change_id} 是内部主键（雪花字符串），后续 execute / 详情用它；</li>
 *   <li>{@code change_no} 是给人看的单号（如 CHG-20261106-001），排障与冲突提示都用它。</li>
 * </ul>
 * 只给其中一个，都会逼前端去做一次额外查询。
 */
public record ChangeSubmitResponse(
        String changeId,
        String changeNo,
        /** DRAFT / PENDING / EXECUTING / EFFECTIVE / REJECTED / CANCELLED / FAILED / ROLLED_BACK */
        String status
) {
}
