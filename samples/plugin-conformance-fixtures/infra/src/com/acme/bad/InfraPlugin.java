package com.acme.bad;

import com.acme.platform.infra.Secret;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

/** 违规样例 2：插件引用平台内部包 **.infra..。 */
public final class InfraPlugin implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        Secret.touch();
        return ScopeResult.absent();
    }

    @Override
    public String implementationId() {
        return "bad-infra:InfraPlugin@1.0.0";
    }
}
