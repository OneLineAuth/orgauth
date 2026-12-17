package com.orgauth.common.branding;

/**
 * 白标配置（v1.5 P2）。
 *
 * <p><b>字段就是前端契约</b>：{@code GET /api/v1/system/branding} 的 data 按这里的字段名
 * 原样输出（全局 Jackson 用 SNAKE_CASE，代码里不重复写 @JsonProperty）。
 * 前端启动时在挂载 App 之前拉一次，写入全局 store；页面标题、左上角 Logo、
 * Element Plus 主色、登录页文案、页脚全部从这里取。</p>
 *
 * <p><b>缺省值必须与改造前完全一致</b>：没配置白标的部署，界面一个像素都不该变。
 * 因此 {@link #DEFAULT} 里的字符串是从旧登录页/页头逐字搬过来的，不是新写的文案。</p>
 *
 * <p>空字符串的语义：{@code logo_url} / {@code favicon_url} / {@code demoNotice} 为空表示"不设置"，
 * 前端回落到文字 Logo / 浏览器默认图标 / 不显示演示提示，而不是渲染一个坏掉的 img 或空提示条。</p>
 *
 * @param productName  产品名（页头、浏览器标题）
 * @param logoUrl      Logo 图片地址；空表示使用 productName 文字
 * @param themePrimary 主色（必须是 #RGB / #RRGGBB[AA]，否则回落默认值）
 * @param loginTitle   登录页主标题
 * @param loginSubtitle 登录页说明文案
 * @param footerText   页脚版权/提示文案
 * @param faviconUrl   站点图标地址；空表示不设置
 * @param demoNotice   演示环境提示；空表示不显示（生产环境必须为空）
 */
public record Branding(
        String productName,
        String logoUrl,
        String themePrimary,
        String loginTitle,
        String loginSubtitle,
        String footerText,
        String faviconUrl,
        String demoNotice
) {

    public static final String DEFAULT_PRODUCT_NAME = "组织权限底座";
    public static final String DEFAULT_THEME_PRIMARY = "#2563eb";
    public static final String DEFAULT_LOGIN_TITLE = "集团组织权限平台";
    /**
     * 登录页说明文案。
     *
     * <p><b>必须描述"当前实际生效的登录方式"，不得写成能力宣传。</b>
     * 早期版本这里写的是"使用企业统一身份登录……按 OIDC 授权码模式换取访问令牌"，
     * 但平台默认是本地账号登录（{@code auth.mode=local}），客户看到会以为开箱即支持 OIDC，
     * 进而追问对接方式——文案与事实不符，比没有文案更糟。</p>
     *
     * <p>接入企业 IdP 的部署，由部署级品牌配置（{@code ORGAUTH_BRAND_LOGIN_SUBTITLE}）覆盖本默认值。</p>
     */
    public static final String DEFAULT_LOGIN_SUBTITLE = "请使用管理员分配的账号登录。";
    public static final String DEFAULT_FOOTER_TEXT = "登录即表示同意内部系统使用规范";

    /** OrgAuth出厂白标：改这里之前先确认"缺省视觉与旧版一致"。 */
    public static final Branding DEFAULT = new Branding(
            DEFAULT_PRODUCT_NAME,
            "",
            DEFAULT_THEME_PRIMARY,
            DEFAULT_LOGIN_TITLE,
            DEFAULT_LOGIN_SUBTITLE,
            DEFAULT_FOOTER_TEXT,
            "",
            "");

    public Branding {
        productName = def(productName, DEFAULT_PRODUCT_NAME);
        logoUrl = blankToEmpty(logoUrl);
        themePrimary = normalizeTheme(themePrimary);
        loginTitle = def(loginTitle, DEFAULT_LOGIN_TITLE);
        loginSubtitle = def(loginSubtitle, DEFAULT_LOGIN_SUBTITLE);
        footerText = def(footerText, DEFAULT_FOOTER_TEXT);
        faviconUrl = blankToEmpty(faviconUrl);
        // 演示提示没有默认文案：空就是"不显示"，绝不能在代码里写死提示语。
        demoNotice = blankToEmpty(demoNotice);
    }

    /** #RGB / #RGBA / #RRGGBB / #RRGGBBAA；其余一律视为未配置。 */
    private static String normalizeTheme(String value) {
        String candidate = blankToEmpty(value);
        if (candidate.isEmpty()) {
            return DEFAULT_THEME_PRIMARY;
        }
        String hex = candidate.startsWith("#") ? candidate.substring(1) : candidate;
        boolean hexOnly = hex.chars().allMatch(c -> Character.digit(c, 16) >= 0);
        if (!hexOnly || !(hex.length() == 3 || hex.length() == 4 || hex.length() == 6 || hex.length() == 8)) {
            return DEFAULT_THEME_PRIMARY;
        }
        return "#" + hex.toLowerCase();
    }

    private static String def(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
