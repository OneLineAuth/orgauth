package com.example.orgauth.plugin.bad;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

/** 违反禁止项：插件夹带 DDL。 */
public final class DdlScopeResolver implements ScopeResolver {

    @SuppressWarnings("unused")
    private static final String DDL = "CREATE TABLE plugin_evil (id varchar(64) primary key)";

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
    }
}
