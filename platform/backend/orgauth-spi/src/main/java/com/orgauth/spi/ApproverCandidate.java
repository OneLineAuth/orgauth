package com.orgauth.spi;

/**
 * 有权审批的人（ADR-014 E3）。
 *
 * <p><b>不是"批准/驳回"</b>：这里只回答"谁有权批、依据是什么、优先级多少"，
 * 审批动作本身由业务系统完成，OrgAuth不产生审批结论。</p>
 *
 * @param assignmentId 候选人的任职 id（审批权绑定在任职上，不是"人"上）
 * @param partyId      人 id
 * @param basis        可解释依据（如规则/角色/金额档），进审计；不参与判定
 * @param priority     优先级，越小越优先
 */
public record ApproverCandidate(
        String assignmentId,
        String partyId,
        String basis,
        int priority
) {
}
