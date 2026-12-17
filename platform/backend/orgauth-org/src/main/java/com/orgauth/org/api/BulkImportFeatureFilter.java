package com.orgauth.org.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 批量导入功能开关（B-11）。
 *
 * <p><b>为什么在过滤器里拦，而不是每个 Controller 方法加一行 if</b>：
 * 导入入口有组织/法人/岗位三组、十余个端点；逐方法加守卫，新增端点时一定会漏。
 * 这里按路径前缀统一拦，端点保留不动，开关只影响"是否对外可用"。</p>
 *
 * <p><b>为什么默认关闭</b>：大批量导入的稳定性未验证（内存、批大小、回滚边界），
 * 先在入口处关闭；压测通过后把 {@code orgauth.features.bulk-import-enabled}
 * 或环境变量 {@code ORGAUTH_BULK_IMPORT_ENABLED} 置为 true 并重启即可开放，无需改代码。</p>
 *
 * <p>返回 403 + 明确文案（不是 404）：调用方看日志时应能区分
 * "功能被策略关闭"与"地址写错"。</p>
 */
@Component
public class BulkImportFeatureFilter extends OncePerRequestFilter {

    static final String IMPORT_PATH_PREFIX = "/api/v1/imports";
    static final String DISABLED_MESSAGE =
            "批量导入功能暂未开放：大批量导入稳定性尚未通过压测，待验证通过后再开放";

    private final boolean enabled;

    public BulkImportFeatureFilter(
            @Value("${orgauth.features.bulk-import-enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null || !path.startsWith(IMPORT_PATH_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (enabled) {
            filterChain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"TS-COM-9011\",\"message\":\""
                + DISABLED_MESSAGE + "\",\"data\":null}");
    }
}
