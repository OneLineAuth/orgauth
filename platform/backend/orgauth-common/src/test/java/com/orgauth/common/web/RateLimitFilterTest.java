package com.orgauth.common.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {

    @Test
    void loginIsLimitedPerIp() throws Exception {
        RateLimitProperties props = new RateLimitProperties();
        props.setLoginPerMinute(2);
        RateLimitFilter filter = new RateLimitFilter(props);

        assertThat(call(filter, "POST", "/api/v1/auth/login", "10.0.0.1").getStatus()).isEqualTo(200);
        assertThat(call(filter, "POST", "/api/v1/auth/login", "10.0.0.1").getStatus()).isEqualTo(200);
        assertThat(call(filter, "POST", "/api/v1/auth/login", "10.0.0.1").getStatus()).isEqualTo(429);
        assertThat(call(filter, "POST", "/api/v1/auth/login", "10.0.0.2").getStatus()).isEqualTo(200);
    }

    @Test
    void checkIsLimitedPerApiKey() throws Exception {
        RateLimitProperties props = new RateLimitProperties();
        props.setCheckPerMinute(1);
        RateLimitFilter filter = new RateLimitFilter(props);

        assertThat(callCheck(filter, "k1").getStatus()).isEqualTo(200);
        assertThat(callCheck(filter, "k1").getStatus()).isEqualTo(429);
        assertThat(callCheck(filter, "k2").getStatus()).isEqualTo(200);
    }

    /**
     * P0-3 回归：默认值必须与单机能力匹配（≥ 6,000/min），不能退回 120/min。
     * 这里直接断言配置对象 + 用 200 次请求证明默认桶不会在第 121 次翻 429。
     */
    @Test
    void defaultCheckLimitIsConfigurableAndHighEnough() throws Exception {
        RateLimitProperties props = new RateLimitProperties();
        assertThat(props.getCheckPerMinute())
                .as("P0-3：默认 /check 限流必须 ≥ 6000/min")
                .isGreaterThanOrEqualTo(6_000);
        assertThat(props.getCheckPerMinute()).isEqualTo(600_000);

        RateLimitFilter filter = new RateLimitFilter(props);
        for (int i = 0; i < 200; i++) {
            assertThat(callCheck(filter, "perf-key").getStatus())
                    .as("默认限流下第 %s 次请求不得 429", i + 1)
                    .isEqualTo(200);
        }

        // 可配置：调小后立即生效，证明不是把限流删掉
        props.setCheckPerMinute(2);
        RateLimitFilter strict = new RateLimitFilter(props);
        assertThat(callCheck(strict, "k1").getStatus()).isEqualTo(200);
        assertThat(callCheck(strict, "k1").getStatus()).isEqualTo(200);
        assertThat(callCheck(strict, "k1").getStatus()).isEqualTo(429);
    }

    /**
     * ADR-018 §4：多节点限流保留内存计数，但阈值按节点数放大。
     * 2 节点每节点 2/min → 每个节点自己的桶能放 4 次（集群总量 8），
     * 绝不因为"另一节点也在计数"而提前 429。
     */
    @Test
    void nodeCountScalesThresholdWithoutSharingCounters() throws Exception {
        RateLimitProperties props = new RateLimitProperties();
        props.setCheckPerMinute(2);
        props.setNodeCount(2);
        assertThat(props.effectiveCheckPerMinute()).isEqualTo(4);

        RateLimitFilter filter = new RateLimitFilter(props);
        for (int i = 0; i < 4; i++) {
            assertThat(callCheck(filter, "scaled-key").getStatus())
                    .as("节点数 2 × 每节点 2 = 第 %s 次仍应放行", i + 1)
                    .isEqualTo(200);
        }
        assertThat(callCheck(filter, "scaled-key").getStatus()).isEqualTo(429);
    }

    @Test
    void defaultNodeCountKeepsSingleNodeBehaviour() {
        RateLimitProperties props = new RateLimitProperties();
        assertThat(props.getNodeCount()).isEqualTo(1);
        assertThat(props.effectiveCheckPerMinute()).isEqualTo(props.getCheckPerMinute());
    }

    private MockHttpServletResponse call(RateLimitFilter filter, String method, String path, String ip)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr(ip);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private MockHttpServletResponse callCheck(RateLimitFilter filter, String apiKey) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/check");
        request.setRemoteAddr("10.0.0.3");
        request.addHeader("X-API-Key", apiKey);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
