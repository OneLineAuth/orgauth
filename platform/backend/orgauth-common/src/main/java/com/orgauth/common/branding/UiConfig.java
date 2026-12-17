package com.orgauth.common.branding;

import java.util.Map;

/**
 * 前端配置包（v1.5 P3 档 1 的接口载荷）。
 *
 * <p>{@code GET /api/v1/system/ui-config} 返回
 * {@code {pages: {role: {...}}, features: {bulk_import_enabled: false}}}。
 * 页面 key 由前端约定（当前 {@code role}），平台只负责“配置从这里来”。
 * 未出现在配置里的页面/字段/功能开关，前端必须回落到内置默认值——同样是为了
 * “没配置时界面与现在完全一致”。</p>
 *
 * <p><b>features 为什么是部署级而不是租户级</b>：批量导入是否开放取决于平台
 * 稳定性验证（压测）结果，而不是某个租户的偏好；放在部署配置里，升级/回滚
 * 只需改一个环境变量并重启，不用碰数据库。</p>
 */
public record UiConfig(Map<String, UiPageConfig> pages, Map<String, Boolean> features) {

    public UiConfig {
        pages = pages == null ? Map.of() : Map.copyOf(pages);
        features = features == null ? Map.of() : Map.copyOf(features);
    }

    /** 兼容旧调用（只关心页面配置的测试/构造方）。 */
    public UiConfig(Map<String, UiPageConfig> pages) {
        this(pages, Map.of());
    }
}
