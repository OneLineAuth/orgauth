package com.orgauth.spi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 条件求值结果：<b>只有一个布尔真假</b>（ADR-014 E4）。
 *
 * <p>类型里没有 decision，也没有"拒绝原因"以外的语义：求值失败必须是 {@code false}
 * （收紧），绝不能是 true——"条件写错了"与"条件成立"在授权上是两件相反的事。</p>
 *
 * @param value      布尔真假；只有在 {@code absent=false} 时才有意义
 * @param usedFields 本次求值实际读取的字段名（白名单内），供审计与可解释性
 * @param dslVersion 实现实际使用的 DSL 版本
 * @param reason     可解释原因（语法错 / 未知字段 / 超时……），不参与判定
 * @param absent     true = 本扩展点未参与（默认实现），内核保持既有行为
 */
public record EvalResult(
        boolean value,
        List<String> usedFields,
        String dslVersion,
        String reason,
        boolean absent
) {

    public EvalResult {
        List<String> copy = new ArrayList<>();
        if (usedFields != null) {
            for (String field : usedFields) {
                if (field != null && !field.isBlank()) {
                    copy.add(field);
                }
            }
        }
        usedFields = Collections.unmodifiableList(copy);
    }

    /** 未参与（默认实现）。 */
    public static EvalResult none() {
        return new EvalResult(false, List.of(), null, "NO_EXTENSION", true);
    }

    /** 求出真假。 */
    public static EvalResult of(boolean value, List<String> usedFields, String dslVersion) {
        return new EvalResult(value, usedFields, dslVersion, null, false);
    }

    /** 求值失败 / 超时：一律 false（收紧），并带可解释原因。 */
    public static EvalResult falseResult(String reason, String dslVersion) {
        return new EvalResult(false, List.of(), dslVersion, reason, false);
    }
}
