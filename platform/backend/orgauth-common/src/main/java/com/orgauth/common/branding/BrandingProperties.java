package com.orgauth.common.branding;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 部署级白标配置（v1.5 P2，优先级最高）。
 *
 * <p>两种写法等价（Spring Boot 宽松绑定 + {@link BrandingService} 的显式环境变量兜底）：</p>
 * <pre>
 * orgauth.brand.product-name: 某某集团权限中心
 * ORGAUTH_BRAND_PRODUCT_NAME=某某集团权限中心
 * </pre>
 *
 * <p>为什么不给字段写默认值：默认值只允许有一个来源（{@link Branding#DEFAULT}）。
 * 这里全用空串表示"未配置"，解析器再按 部署级 → 插件 manifest → OrgAuth默认值 逐级回落。</p>
 */
@ConfigurationProperties(prefix = "orgauth.brand")
public class BrandingProperties {

    private String productName = "";
    private String logoUrl = "";
    private String themePrimary = "";
    private String loginTitle = "";
    private String loginSubtitle = "";
    private String footerText = "";
    private String faviconUrl = "";
    /** 演示环境提示；空表示不显示（生产默认空）。 */
    private String demoNotice = "";

    public String getProductName() {
        return productName;
    }

    public void setProductName(String productName) {
        this.productName = productName;
    }

    public String getLogoUrl() {
        return logoUrl;
    }

    public void setLogoUrl(String logoUrl) {
        this.logoUrl = logoUrl;
    }

    public String getThemePrimary() {
        return themePrimary;
    }

    public void setThemePrimary(String themePrimary) {
        this.themePrimary = themePrimary;
    }

    public String getLoginTitle() {
        return loginTitle;
    }

    public void setLoginTitle(String loginTitle) {
        this.loginTitle = loginTitle;
    }

    public String getLoginSubtitle() {
        return loginSubtitle;
    }

    public void setLoginSubtitle(String loginSubtitle) {
        this.loginSubtitle = loginSubtitle;
    }

    public String getFooterText() {
        return footerText;
    }

    public void setFooterText(String footerText) {
        this.footerText = footerText;
    }

    public String getFaviconUrl() {
        return faviconUrl;
    }

    public void setFaviconUrl(String faviconUrl) {
        this.faviconUrl = faviconUrl;
    }

    public String getDemoNotice() {
        return demoNotice;
    }

    public void setDemoNotice(String demoNotice) {
        this.demoNotice = demoNotice;
    }
}
