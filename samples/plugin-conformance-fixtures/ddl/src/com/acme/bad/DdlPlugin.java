package com.acme.bad;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

/** 违规样例 3：插件字节码里含 DDL 字符串。 */
public final class DdlPlugin implements ScopeResolver {

    /** 平台禁止插件执行 DDL；这个常量会被契约检查的常量池扫描命中。 */
    public static final String BAD_SQL = "CREATE TABLE plugin_bad (id VARCHAR(64));";

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        return ScopeResult.absent();
    }

    @Override
    public String implementationId() {
        return "bad-ddl:DdlPlugin@1.0.0";
    }
}
