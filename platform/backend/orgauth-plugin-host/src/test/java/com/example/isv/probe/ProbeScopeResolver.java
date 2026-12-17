package com.example.isv.probe;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import java.util.List;

/** 插件 A：它只能看到自己的 jar，不应看到插件 B 的 HiddenHelper。 */
public final class ProbeScopeResolver implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.setIds(List.of("OU-PROBE"), "PROBE_PLUGIN");
    }
}
