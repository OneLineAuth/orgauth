package com.example.orgauth.plugin.good;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import java.util.List;

/** 正常插件实现：用于验证 manifest → 类加载 → Spring 注册链路。 */
public final class GoodScopeResolver implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.setIds(List.of("OU-OK"), "GOOD_PLUGIN");
    }
}
