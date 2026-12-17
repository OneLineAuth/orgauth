package com.orgauth.common.branding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;

import java.util.Map;

/**
 * 白标解析：<b>部署级 > 插件 manifest > OrgAuth默认值</b>（v1.5 P2）。
 *
 * <p>为什么部署级最高：白标是"这个部署卖给谁"的信息，属于部署方；
 * 插件是 ISV 交付物，只能给"默认皮肤"，不能覆盖客户自己贴的牌子。
 * 反过来，如果客户没配，插件作者的 branding 才有意义。</p>
 *
 * <p><b>环境变量为什么单独读</b>：需求明确要求 {@code ORGAUTH_BRAND_PRODUCT_NAME} 这类变量名。
 * Spring 的宽松绑定对 {@code orgauth.brand.product-name} 通常也能从
 * {@code ORGAUTH_BRAND_PRODUCT_NAME} 绑上来，但这条链路依赖 Binder 的映射细节；
 * 验收是"改环境变量重启就必须生效"，所以这里把环境变量作为显式第一优先级读一次，
 * 同时保留配置文件写法（{@link BrandingProperties}）。</p>
 *
 * <p>每次请求都解析一次：白标是小对象，读取成本可忽略；缓存反而会让
 * "改配置重启"（本版明确不做热更新）看起来像没生效。</p>
 */
public class BrandingService {

    private static final Logger log = LoggerFactory.getLogger(BrandingService.class);

    private final Environment environment;
    private final BrandingProperties properties;
    private final ObjectProvider<BrandingManifestSource> manifestSource;

    public BrandingService(Environment environment,
                           BrandingProperties properties,
                           ObjectProvider<BrandingManifestSource> manifestSource) {
        this.environment = environment;
        this.properties = properties;
        this.manifestSource = manifestSource;
    }

    public Branding resolve() {
        Map<String, String> manifest = readManifestBranding();
        return new Branding(
                resolve("ORGAUTH_BRAND_PRODUCT_NAME", "orgauth.brand.product-name",
                        properties.getProductName(), manifest, "product_name"),
                resolve("ORGAUTH_BRAND_LOGO_URL", "orgauth.brand.logo-url",
                        properties.getLogoUrl(), manifest, "logo_url"),
                resolve("ORGAUTH_BRAND_THEME_PRIMARY", "orgauth.brand.theme-primary",
                        properties.getThemePrimary(), manifest, "theme_primary"),
                resolve("ORGAUTH_BRAND_LOGIN_TITLE", "orgauth.brand.login-title",
                        properties.getLoginTitle(), manifest, "login_title"),
                resolve("ORGAUTH_BRAND_LOGIN_SUBTITLE", "orgauth.brand.login-subtitle",
                        properties.getLoginSubtitle(), manifest, "login_subtitle"),
                resolve("ORGAUTH_BRAND_FOOTER_TEXT", "orgauth.brand.footer-text",
                        properties.getFooterText(), manifest, "footer_text"),
                resolve("ORGAUTH_BRAND_FAVICON_URL", "orgauth.brand.favicon-url",
                        properties.getFaviconUrl(), manifest, "favicon_url"),
                resolve("ORGAUTH_BRAND_DEMO_NOTICE", "orgauth.brand.demo-notice",
                        properties.getDemoNotice(), manifest, "demo_notice"));
    }

    /**
     * 部署级（环境变量 / 配置文件）→ 插件 manifest → 默认值。
     * 空白值视为"未配置"，否则一个空串会把默认文案清成空白页。
     */
    private String resolve(String envKey,
                           String propertyKey,
                           String propertiesValue,
                           Map<String, String> manifest,
                           String manifestKey) {
        String fromEnv = environment == null ? null : environment.getProperty(envKey);
        if (hasText(fromEnv)) {
            return fromEnv.trim();
        }
        if (hasText(propertiesValue)) {
            return propertiesValue.trim();
        }
        // properties bean 在部分测试/非标准启动路径下可能未绑定，再查一次 Environment 兜底
        String fromProperties = environment == null ? null : environment.getProperty(propertyKey);
        if (hasText(fromProperties)) {
            return fromProperties.trim();
        }
        String fromManifest = manifest.get(manifestKey);
        return hasText(fromManifest) ? fromManifest.trim() : null;
    }

    private Map<String, String> readManifestBranding() {
        BrandingManifestSource source = manifestSource == null ? null : manifestSource.getIfAvailable();
        if (source == null) {
            return Map.of();
        }
        try {
            Map<String, String> branding = source.branding();
            return branding == null ? Map.of() : branding;
        } catch (RuntimeException e) {
            // 插件侧读 manifest 失败不允许把 /system/branding 打成 500：
            // 白标是展示层信息，宁可回落默认值。
            log.warn("[branding] 读取插件 manifest 白标失败，回落部署级/默认值：{}", e.getMessage());
            return Map.of();
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
