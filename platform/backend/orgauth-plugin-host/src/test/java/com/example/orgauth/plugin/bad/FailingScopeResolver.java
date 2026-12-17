package com.example.orgauth.plugin.bad;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

/** 构造器直接抛异常：验证"插件初始化异常不阻断平台启动"。 */
public final class FailingScopeResolver implements ScopeResolver {

    public FailingScopeResolver() {
        throw new IllegalStateException("demo plugin boom");
    }

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
    }
}
