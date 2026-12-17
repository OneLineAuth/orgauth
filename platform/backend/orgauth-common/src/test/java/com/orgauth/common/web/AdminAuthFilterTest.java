package com.orgauth.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v1.5 P2/P3：白标与前端配置包必须免鉴权（登录页就要能读）。
 *
 * <p>local 模式是"必须带 Bearer"的最严模式：这条用例证明
 * `/api/v1/system/branding`、`/api/v1/system/ui-config` 在没有令牌时仍然放行，
 * 而普通业务接口仍然 401。</p>
 */
class AdminAuthFilterTest {

    private static AdminAuthFilter filter(String mode) {
        AdminAuthProperties properties = new AdminAuthProperties();
        properties.setMode(mode);
        return new AdminAuthFilter(properties, new AdminTokenService(new ObjectMapper(), "test-secret"));
    }

    private static int statusFor(String path) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter("local").doFilter(new MockHttpServletRequest("GET", path),
                response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void brandingIsPublicEvenInLocalAuthMode() throws Exception {
        assertThat(statusFor("/api/v1/system/branding")).isEqualTo(200);
    }

    @Test
    void uiConfigIsPublicEvenInLocalAuthMode() throws Exception {
        assertThat(statusFor("/api/v1/system/ui-config")).isEqualTo(200);
    }

    @Test
    void authConfigIsPublicEvenInLocalAuthMode() throws Exception {
        // 登录页在渲染前必须能读到模式；受鉴权会退化成"猜模式"。
        assertThat(statusFor("/api/v1/system/auth-config")).isEqualTo(200);
    }

    @Test
    void businessApiStillRequiresTokenInLocalAuthMode() throws Exception {
        assertThat(statusFor("/api/v1/roles")).isEqualTo(401);
    }
}
