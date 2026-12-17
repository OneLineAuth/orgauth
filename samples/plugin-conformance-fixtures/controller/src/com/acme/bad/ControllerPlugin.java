package com.acme.bad;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;
import org.springframework.web.bind.annotation.RestController;

/** 违规样例 1：插件注册了 Controller（平台禁止）。 */
@RestController
public final class ControllerPlugin implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
    }

    @Override
    public String implementationId() {
        return "bad-controller:ControllerPlugin@1.0.0";
    }
}
