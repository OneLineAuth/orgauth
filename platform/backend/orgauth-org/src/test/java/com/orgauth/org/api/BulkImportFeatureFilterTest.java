package com.orgauth.org.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-11：批量导入默认关闭时接口必须 403 + 明确提示；打开开关后原样放行。
 * 导入接口本身保留（不删除），只由部署开关控制可用性。
 */
class BulkImportFeatureFilterTest {

    @Test
    @DisplayName("开关关闭：/api/v1/imports/** 返回 403 与「批量导入功能暂未开放」")
    void disabled_returns403WithMessage() throws Exception {
        BulkImportFeatureFilter filter = new BulkImportFeatureFilter(false);
        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/api/v1/imports/org-units/preview");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("批量导入功能暂未开放");
        assertThat(response.getContentAsString()).contains("TS-COM-9011");
        // 没有继续走业务链，导入服务根本不会被调用
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    @DisplayName("开关打开：请求原样放行")
    void enabled_passesThrough() throws Exception {
        BulkImportFeatureFilter filter = new BulkImportFeatureFilter(true);
        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/api/v1/imports/org-units/preview");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isSameAs(request);
    }

    @Test
    @DisplayName("非导入路径不受开关影响")
    void otherPaths_areNotFiltered() throws Exception {
        BulkImportFeatureFilter filter = new BulkImportFeatureFilter(false);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/org-tree");

        assertThat(filter.shouldNotFilter(request)).isTrue();
    }
}
