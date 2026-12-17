package com.orgauth.common.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class AdminRbacFilterTest {

    private static AdminRbacFilter filter(String mode) {
        AdminAuthProperties p = new AdminAuthProperties();
        p.setMode(mode);
        return new AdminRbacFilter(p);
    }

    private static MockHttpServletRequest request(String method, String path, String role) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, path);
        r.setAttribute(AdminAuthFilter.ROLE_ATTR, role);
        return r;
    }

    @Test
    void auditorCannotWrite() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter("gateway").doFilter(request("POST", "/api/v1/persons", "auditor"),
                res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(403);
    }

    @Test
    void operatorCanWriteChangesOnly() throws Exception {
        MockHttpServletResponse allow = new MockHttpServletResponse();
        filter("gateway").doFilter(request("POST", "/api/v1/org-changes/preview", "operator"),
                allow, new MockFilterChain());
        assertThat(allow.getStatus()).isEqualTo(200);

        MockHttpServletResponse deny = new MockHttpServletResponse();
        filter("gateway").doFilter(request("POST", "/api/v1/persons", "operator"),
                deny, new MockFilterChain());
        assertThat(deny.getStatus()).isEqualTo(403);
    }

    @Test
    void tenantAdminCanWrite() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter("gateway").doFilter(request("POST", "/api/v1/persons", "tenant_admin"),
                res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void devModeSkipsRbac() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter("dev").doFilter(request("POST", "/api/v1/persons", "auditor"),
                res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(200);
    }
}
