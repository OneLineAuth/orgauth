package com.orgauth.spi;

/**
 * E4 · 条件求值（ADR-014）：条件表达式 + 上下文 → <b>布尔真假</b>。
 *
 * <p><b>只返回布尔</b>：{@link EvalResult#value()} 是 boolean。扩展写不出 ALLOW/DENY，
 * 也写不出"允许但……"这类中间态。授权合成永远在内核。</p>
 *
 * <p><b>失败一律 false（收紧）</b>：语法错 / 未知标识符 / 未知函数 / 深度超限 / 超时 / 异常
 * 全部为 false，绝不 true。返回 null 同样由框架按 false 处理。</p>
 */
@SpiContract(version = "1.0")
public interface ConditionEvaluator extends SpiExtension {

    EvalResult evaluate(EvalRequest request);
}
