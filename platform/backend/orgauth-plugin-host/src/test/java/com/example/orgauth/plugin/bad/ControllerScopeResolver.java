package com.example.orgauth.plugin.bad;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;
import org.springframework.web.bind.annotation.RestController;

/** 违反禁止项：插件类标注 @RestController。 */
@RestController
public final class ControllerScopeResolver implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
    }
}
