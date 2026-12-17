package com.example.isv.hidden;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import java.util.List;

/** 插件 B：jar 里同时包含 HiddenHelper。 */
public final class HiddenPluginResolver implements ScopeResolver {

    private final HiddenHelper helper = new HiddenHelper();

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.setIds(List.of(helper.marker()), "HIDDEN_PLUGIN");
    }
}
