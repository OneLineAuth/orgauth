package com.example.orgauth.plugin;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import java.util.List;

/**
 * 插件模板的示例 SPI 实现：按部门编码前缀收窄可见组织。
 *
 * <p>把本类替换成你的业务逻辑即可；只需保留 {@code implements ScopeResolver} 与
 * {@code implementationId()}，平台就能发现并注册它。</p>
 *
 * <p>行为约定（可直接改）：</p>
 * <ul>
 *   <li>资源属性没有 {@code dept_code}：返回 {@link ScopeResult#absent()}，表示本扩展不参与；</li>
 *   <li>{@code dept_code} 以 {@value #DEFAULT_PREFIX} 开头：只返回资源所属组织；</li>
 *   <li>前缀不匹配 / 缺少组织 id：返回空集（收紧，不是放行）。</li>
 * </ul>
 */
public final class TemplateScopeResolver implements ScopeResolver {

    /** 示例部门编码前缀；你的插件可以改成自己的业务规则。 */
    public static final String DEFAULT_PREFIX = "OU-";

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        if (request == null) {
            return ScopeResult.absent();
        }
        String deptCode = request.resourceAttrs().get("dept_code");
        if (deptCode == null || deptCode.isBlank()) {
            return ScopeResult.absent();
        }
        if (!deptCode.startsWith(DEFAULT_PREFIX)) {
            return ScopeResult.empty("DEPT_PREFIX_MISS:" + deptCode);
        }
        String orgId = request.resourceOrgUnitId();
        if (orgId == null || orgId.isBlank()) {
            orgId = request.resourceAttrs().get("org_id");
        }
        if (orgId == null || orgId.isBlank()) {
            return ScopeResult.empty("DEPT_ORG_MISSING");
        }
        return ScopeResult.setIds(List.of(orgId), "DEPT_PREFIX_MATCH:" + deptCode);
    }

    /** 写进决策日志 spi_used.impl，便于运维识别插件与版本。 */
    @Override
    public String implementationId() {
        return "plugin-template:TemplateScopeResolver@1.0.0";
    }
}
