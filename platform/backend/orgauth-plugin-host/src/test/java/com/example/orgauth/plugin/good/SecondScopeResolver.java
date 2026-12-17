package com.example.orgauth.plugin.good;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import java.util.List;

/** 第二个正常实现：用于 ServiceLoader 发现与多插件测试。 */
public final class SecondScopeResolver implements ScopeResolver {

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.setIds(List.of("OU-SECOND"), "SECOND_PLUGIN");
    }
}
