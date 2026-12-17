package com.orgauth.spi.defaults;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

/**
 * 内置默认范围解析：<b>无扩展</b>。
 *
 * <p>返回 {@link ScopeResult#absent()}（不是空集、不是全集）：
 * 内核保持自己既有的范围策略解释，判定结果与 v1.2 逐条一致。
 * 这正是"默认必须等于当前行为"的落点——若默认返回 EMPTY，所有存量租户会在升级后
 * 立刻全部被拒；若返回 SET_ALL，则是绕过策略的越权。</p>
 */
public final class DefaultScopeResolver implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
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
