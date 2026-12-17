package com.orgauth.spi;

/**
 * E3 · 审批人解析（ADR-014）：业务单据 → 有权审批的人。
 *
 * <p><b>不是审批结论</b>：{@link ApproverResult} 只有候选人列表与依据，
 * 没有"批准/驳回"字段。审批动作发生在业务系统，OrgAuth只提供"谁有权批"这个事实。</p>
 *
 * <p><b>失败语义</b>：异常 / 超时 → 空列表 + 框架标记降级，调用方转人工兜底；
 * <b>禁止</b>返回"默认审批人"（默认审批人是最典型的越权来源）。</p>
 */
@SpiContract(version = "1.0")
public interface ApproverResolver extends SpiExtension {

    ApproverResult resolve(ApproverRequest request);
}
