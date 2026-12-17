package com.orgauth.spi;

/**
 * {@link ConditionEvaluator} 的输入：条件表达式 + 上下文（ADR-014 E4）。
 *
 * @param expression 条件表达式（DSL 白名单语法，不是 SpEL 原文）
 * @param context    只读求值上下文
 * @param dslVersion 调用方要求的 DSL 版本；null 表示实现自选，实现须在结果里回报实际版本
 */
public record EvalRequest(
        String expression,
        EvalContext context,
        String dslVersion
) {
}
