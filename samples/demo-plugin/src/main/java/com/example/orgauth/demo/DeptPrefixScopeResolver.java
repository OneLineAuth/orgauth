package com.example.orgauth.demo;

import com.orgauth.spi.ScopeRequest;
import com.orgauth.spi.ScopeResolver;
import com.orgauth.spi.ScopeResult;

import java.util.List;

/**
 * Demo 插件：按部门编码前缀收窄可见组织。
 *
 * <h2>行为</h2>
 * <ul>
 *   <li>请求资源属性里没有 {@code dept_code} → 返回 {@link ScopeResult#absent()}，
 *       表示"本扩展不参与"，平台行为与没装插件完全一致（不破坏存量调用）；</li>
 *   <li>{@code dept_code} 以 {@code dept_prefix}（默认 {@code OU-DEMO-}）开头 →
 *       返回 {@link ScopeResult#setIds}，范围只含资源所属组织；</li>
 *   <li>前缀不匹配 / 缺少 org_id → 返回空集（收紧，不是放行）。</li>
 * </ul>
 *
 * <p><b>为什么用 absent 而不是空集处理"没传 dept_code"</b>：/check 的存量调用方不会带这个
 * 业务属性；把"没传"解释成"不匹配"会让装一个 demo 插件就拒掉所有请求。默认路径必须等于
 * 平台原行为，这是 ADR-014 的底线。</p>
 *
 * <p>本类只依赖 {@code com.orgauth.spi}：父委托白名单允许它，
 * 插件因此与平台共享 SPI 接口的同一个 Class 对象。</p>
 */
public final class DeptPrefixScopeResolver implements ScopeResolver {

    /** 默认部门编码前缀；调用方可用资源属性 dept_prefix 覆盖。 */
    public static final String DEFAULT_DEPT_PREFIX = "OU-DEMO-";

    @Override
    public ScopeResult resolve(ScopeRequest request) {
        if (request == null) {
            return ScopeResult.absent();
        }
        String deptCode = request.resourceAttrs().get("dept_code");
        if (deptCode == null || deptCode.isBlank()) {
            // 没有声明业务属性：本扩展不参与，平台保持默认范围语义。
            return ScopeResult.absent();
        }
        String prefix = request.resourceAttrs().getOrDefault("dept_prefix", DEFAULT_DEPT_PREFIX);
        if (prefix == null || prefix.isBlank() || !deptCode.startsWith(prefix)) {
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

    /**
     * 审计标识：写进 {@code spi_used.impl}，运维能直接看出是哪个插件版本在跑。
     * 不覆写时默认是类名，同样可审计；这里带上版本便于 demo 展示。
     */
    @Override
    public String implementationId() {
        return "demo-plugin:DeptPrefixScopeResolver@1.0.0";
    }
}
