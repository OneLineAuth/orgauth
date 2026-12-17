package com.example.orgauth.plugin;

import com.orgauth.spi.ScopeKind;
import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResult;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 模板自带单测：不启动平台、不连数据库，只验证 SPI 返回值语义。 */
class TemplateScopeResolverTest {

    private final TemplateScopeResolver resolver = new TemplateScopeResolver();

    @Test
    void absentWhenDeptCodeMissing() {
        ScopeResult result = resolver.resolve(request(Map.of("org_id", "ORG-1")));
        assertTrue(result.isAbsent(), "没有 dept_code 时必须 absent，不能收紧存量请求");
    }

    @Test
    void returnsResourceOrgWhenPrefixMatches() {
        ScopeResult result = resolver.resolve(
                request(Map.of("dept_code", "OU-A", "org_id", "ORG-1")));
        assertEquals(ScopeKind.SET_IDS, result.kind());
        assertEquals(java.util.Set.of("ORG-1"), result.orgIds());
    }

    @Test
    void emptyScopeWhenPrefixMismatch() {
        ScopeResult result = resolver.resolve(
                request(Map.of("dept_code", "HR-1", "org_id", "ORG-1")));
        assertTrue(result.isEmptyScope(), "前缀不匹配必须收紧为空集");
    }

    private static ScopeRequest request(Map<String, String> attrs) {
        return new ScopeRequest(
                "T-DEMO", null, Map.of(), null,
                "order", "O-1", attrs.get("org_id"), attrs,
                null, null, null);
    }
}
