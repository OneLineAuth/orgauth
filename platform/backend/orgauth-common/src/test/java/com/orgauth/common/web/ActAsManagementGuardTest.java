package com.orgauth.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** 代看态只允许只读白名单；管理面必须 403 TS-ACTAS-1001。 */
class ActAsManagementGuardTest {

    private static AdminAuthFilter filter() {
        AdminAuthProperties props = new AdminAuthProperties();
        props.setMode("gateway");
        props.setGatewaySecret("s");
        props.setActAsEnabled(true);
        return new AdminAuthFilter(props, new AdminTokenService(new ObjectMapper(), "k"));
    }

    private static MockHttpServletResponse call(String method, String path) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.addHeader("X-Admin-Gateway-Secret", "s");
        req.addHeader("X-Tenant-Id", "T-DEMO");
        req.addHeader("X-Actor-Id", "P-DEMO-001");
        req.addHeader("X-Admin-Role", "platform_admin");
        req.addHeader("X-Act-As", "P-ZHANGWEI");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter().doFilter(req, res, new MockFilterChain());
        return res;
    }

    @Test
    void managementApiIsForbidden() throws Exception {
        MockHttpServletResponse res = call("GET", "/api/v1/persons");
        assertThat(res.getStatus()).isEqualTo(403);
        assertThat(res.getContentAsString()).contains("TS-ACTAS-1001")
                .contains("/api/v1/persons");
    }

    @Test
    void whitelistStillPasses() throws Exception {
        for (String[] p : new String[][]{{"GET", "/api/v1/org-tree"}, {"POST", "/api/v1/check"}}) {
            MockHttpServletRequest req = new MockHttpServletRequest(p[0], p[1]);
            req.addHeader("X-Act-As", "P-ZHANGWEI");
            Boolean ok = ReflectionTestUtils.invokeMethod(filter(), "guardActAs",
                    req, "platform_admin", new MockHttpServletResponse());
            assertThat(ok).as(p[0] + " " + p[1]).isTrue();
        }
    }
}
