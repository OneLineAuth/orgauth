package com.acme.good;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

/** 合规样例：只依赖 SPI，不注册 Controller、不引内部包、不含 DDL。 */
public final class GoodScopeResolver implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
    }

    @Override
    public String implementationId() {
        return "good-plugin:GoodScopeResolver@1.0.0";
    }
}
