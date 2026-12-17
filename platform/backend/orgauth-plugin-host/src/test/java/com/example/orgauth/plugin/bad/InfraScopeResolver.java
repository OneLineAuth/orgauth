package com.example.orgauth.plugin.bad;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

/** 违反禁止项：插件字节码引用 **.infra.. 内部包。 */
public final class InfraScopeResolver implements ScopeResolver {

    @SuppressWarnings("unused")
    private final Object helper = new com.example.orgauth.plugin.bad.infra.Helper();

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
    }
}
