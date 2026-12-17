package com.orgauth.common.branding;

import java.util.Map;

/**
 * 插件级白标来源（v1.5 P2 的中间优先级）。
 *
 * <p>实现由"知道插件清单"的模块提供（当前是 authz：它依赖 orgauth-plugin-host）。
 * {@code orgauth-common} 只声明接口，不反向依赖插件宿主——
 * 否则 common 会知道 plugin-host，插件隔离边界会从宿主这里漏回来。</p>
 *
 * <p>只允许使用 <b>已成功加载</b> 的插件 manifest 里的 branding；被拒载/跳过的插件
 * 不能通过白标"留下痕迹"。返回值 key 用 API 字段名（product_name / logo_url / ...）。</p>
 */
@FunctionalInterface
public interface BrandingManifestSource {

    /** 没有插件时返回空 Map，绝不返回 null。 */
    Map<String, String> branding();
}
