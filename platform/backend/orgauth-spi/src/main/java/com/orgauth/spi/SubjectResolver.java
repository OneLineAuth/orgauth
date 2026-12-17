package com.orgauth.spi;

/**
 * E2 · 身份解析（ADR-014）：请求 → 人 + 任职会话。
 *
 * <p><b>不得改变请求声明的维度</b>：{@link SubjectContext} 根本没有维度字段，
 * 入参里的 {@link SubjectRequest#declaredDimension()} 也是只读事实。
 * 扩展<b>写不出</b>"换个维度判"这件事。</p>
 *
 * <p><b>失败语义</b>：无有效任职 / 多候选未指定 → 返回 {@link SubjectContext#absent()}
 * 让内核按自己的解析结果处理；抛异常 / 超时 → 框架标记为"不可用"，
 * 调用方必须收紧为拒绝，<b>不得</b>回落到"以人为主体取并集"（并集即权限放大）。</p>
 *
 * <p><b>v1.3 的调用位置</b>：在隔离闸门之后调用，只用于"确认/收紧"，不参与闸门前的
 * 任职解析——闸门位置是硬约束（ADR-015 D4），把外部解析塞进闸门之前会打开"先按扩展给的
 * 身份查隔离单元"的绕过路径。让身份解析参与闸门前置属于新决策，须另开 ADR。</p>
 */
@SpiContract(version = "1.0")
public interface SubjectResolver extends SpiExtension {

    SubjectContext resolve(SubjectRequest request);
}
