package com.orgauth.spi.defaults;

import com.orgauth.spi.ConditionEvaluator;
import com.orgauth.spi.EvalRequest;
import com.orgauth.spi.EvalResult;

/**
 * 内置默认条件求值：<b>无扩展</b>。
 *
 * <p>返回 {@link EvalResult#absent()}，<b>不是</b> {@code falseResult(...)}：
 * absent 让内核沿用既有行为（当前 {@code CUSTOM_EXPRESSION} 未实现 → 拒绝），
 * 而 falseResult 表示"求值执行过且为假"。两者在审计上必须可区分——
 * 否则无法回答"这条拒绝是因为条件不成立，还是因为根本没有求值器"。</p>
 */
public final class DefaultConditionEvaluator implements ConditionEvaluator {

    @Override
    public EvalResult evaluate(EvalRequest request) {
        return EvalResult.none();
    }

    @Override
    public int getOrder() {
        return Integer.MAX_VALUE;
    }

    @Override
    public boolean builtIn() {
        return true;
    }
}
