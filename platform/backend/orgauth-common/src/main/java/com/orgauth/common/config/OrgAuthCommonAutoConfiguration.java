package com.orgauth.common.config;

import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.outbox.OutboxEventWriter;
import com.orgauth.common.outbox.OutboxMessageMapper;
import com.orgauth.common.tenant.TenantRlsInterceptor;
import com.orgauth.common.temporal.TemporalColumnPolicy;
import com.orgauth.common.temporal.TemporalProperties;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.common.web.GlobalExceptionHandler;
import com.orgauth.common.web.HealthController;
import com.orgauth.common.web.InternalAuthFilter;
import com.orgauth.common.web.RateLimitFilter;
import com.orgauth.common.web.RateLimitProperties;
import com.orgauth.common.web.TenantHeaderFilter;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 公共能力自动装配。
 *
 * <p>为什么用 AutoConfiguration 而不是让各服务 {@code @ComponentScan("com.orgauth")}：
 * 那样会把别的服务的 bean 也扫进来，模块化单体的边界当场就没了（R2 失效）。
 * 各服务只扫自己的包，公共能力通过 {@code META-INF/spring/...AutoConfiguration.imports} 显式装配，
 * 这是 Spring Boot 3 的标准做法，也让"common 到底提供了什么"有唯一清单。
 *
 * <p>所有 bean 都加 {@code @ConditionalOnMissingBean}：允许某个服务在测试里用固定时钟、
 * 假 ID 生成器覆盖内核，而不需要 @MockBean 整个上下文。
 */
@AutoConfiguration
@EnableConfigurationProperties({TemporalProperties.class, IdProperties.class, TenantRlsProperties.class,
        com.orgauth.common.web.AdminAuthProperties.class, RateLimitProperties.class,
        com.orgauth.common.branding.BrandingProperties.class})
public class OrgAuthCommonAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public com.orgauth.common.audit.AuditTrail auditTrail(
            com.orgauth.common.audit.AuditLogMapper mapper,
            com.orgauth.common.id.IdGenerator idGenerator,
            ClockProvider clockProvider,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        return new com.orgauth.common.audit.AuditTrail(
                mapper, idGenerator, clockProvider, objectMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    public ClockProvider clockProvider() {
        return new ClockProvider();
    }

    /**
     * 事务性 outbox 写入器（TD-007：org/assign 共用；消费者在 authz，后续阶段实现）。
     * 不标 @Transactional —— 必须由调用方的业务事务包住。
     */
    @Bean
    @ConditionalOnMissingBean
    public OutboxEventWriter outboxEventWriter(OutboxMessageMapper mapper, IdGenerator idGenerator,
                                               ClockProvider clockProvider,
                                               com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        return new OutboxEventWriter(mapper, idGenerator, clockProvider, objectMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    public IdGenerator idGenerator(ClockProvider clockProvider, IdProperties idProperties) {
        return new IdGenerator(clockProvider, idProperties.getWorkerId(), idProperties.getDatacenterId());
    }

    @Bean
    @ConditionalOnMissingBean
    public TemporalColumnPolicy temporalColumnPolicy(TemporalProperties properties) {
        return properties.toPolicy();
    }

    @Bean
    @ConditionalOnMissingBean
    public TemporalWriteGuard temporalWriteGuard(TemporalColumnPolicy columnPolicy) {
        return new TemporalWriteGuard(columnPolicy);
    }

    @Bean
    @ConditionalOnMissingBean
    public GlobalExceptionHandler globalExceptionHandler() {
        return new GlobalExceptionHandler();
    }

    /**
     * 租户/操作人/trace_id 入口过滤器（TD-006：org/assign/authz 三份副本收口到这里）。
     *
     * <p>用 {@link FilterRegistrationBean} 而不是直接注册 Filter Bean：
     * 前者能显式指定 order 与 URL pattern，且不会出现"Filter Bean + 注册 Bean"双注册。
     * <b>不能</b>让各服务自行 {@code @Component} 再注册一份——那会跑两次，
     * 第二次会把第一次的上下文清掉（表现为租户偶发丢失）。</p>
     */
    @Bean
    @ConditionalOnMissingBean
    public com.orgauth.common.web.AdminTokenService adminTokenService(
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            com.orgauth.common.web.AdminAuthProperties properties) {
        return new com.orgauth.common.web.AdminTokenService(
                objectMapper, properties.getTokenSecret());
    }

    /**
     * 管理端认证：dev 默认透传；gateway 校验可信网关；local 校验 HMAC Token。
     * 放在 TenantHeaderFilter 之后，才能覆盖 header 的 tenant/actor。
     */
    @Bean
    @ConditionalOnMissingBean(name = "rateLimitFilterRegistration")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(
            RateLimitProperties properties) {
        FilterRegistrationBean<RateLimitFilter> registration =
                new FilterRegistrationBean<>(new RateLimitFilter(properties));
        registration.setName("rateLimitFilter");
        registration.addUrlPatterns("/api/v1/auth/login", "/api/v1/check", "/api/v1/check/batch");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 14);
        return registration;
    }

    @Bean
    @ConditionalOnMissingBean
    public HealthController healthController(JdbcTemplate jdbcTemplate) {
        return new HealthController(jdbcTemplate);
    }

    /**
     * 白标（v1.5 P2）：部署级配置 > 插件 manifest > OrgAuth默认值。
     *
     * <p>插件来源用 {@code ObjectProvider} 软依赖：org/assign 没有插件宿主，
     * 它们只需要部署级 + 默认值，不能因为"没有插件"而起不来。</p>
     */
    @Bean
    @ConditionalOnMissingBean
    public com.orgauth.common.branding.BrandingService brandingService(
            org.springframework.core.env.Environment environment,
            com.orgauth.common.branding.BrandingProperties properties,
            org.springframework.beans.factory.ObjectProvider<
                    com.orgauth.common.branding.BrandingManifestSource> manifestSource) {
        return new com.orgauth.common.branding.BrandingService(
                environment, properties, manifestSource);
    }

    /** 前端配置包（v1.5 P3 档 1）：字段标签 / 列显隐 / 字典由后端返回。 */
    @Bean
    @ConditionalOnMissingBean
    public com.orgauth.common.branding.UiConfigService uiConfigService(
            org.springframework.core.env.Environment environment,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        return new com.orgauth.common.branding.UiConfigService(environment, objectMapper);
    }

    /**
     * 控制台运行时认证配置：读 {@code ORGAUTH_ADMIN_AUTH_MODE} 与 {@code ORGAUTH_OIDC_*}。
     *
     * <p>与白标同理放在 common：authz 是当前 /system 的承载服务，org/assign 即使
     * 不暴露该端点，也不该因为"没配 OIDC"而起不来。</p>
     */
    @Bean
    @ConditionalOnMissingBean
    public com.orgauth.common.branding.AuthConfigService authConfigService(
            org.springframework.core.env.Environment environment,
            com.orgauth.common.web.AdminAuthProperties adminAuthProperties) {
        return new com.orgauth.common.branding.AuthConfigService(
                environment, adminAuthProperties);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public com.orgauth.common.branding.SystemConfigController systemConfigController(
            com.orgauth.common.branding.BrandingService brandingService,
            com.orgauth.common.branding.UiConfigService uiConfigService,
            com.orgauth.common.branding.AuthConfigService authConfigService) {
        return new com.orgauth.common.branding.SystemConfigController(
                brandingService, uiConfigService, authConfigService);
    }

    @Bean
    @ConditionalOnMissingBean(name = "adminAuthFilterRegistration")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FilterRegistrationBean<com.orgauth.common.web.AdminAuthFilter> adminAuthFilterRegistration(
            com.orgauth.common.web.AdminAuthProperties properties,
            com.orgauth.common.web.AdminTokenService tokenService) {
        FilterRegistrationBean<com.orgauth.common.web.AdminAuthFilter> registration =
                new FilterRegistrationBean<>(new com.orgauth.common.web.AdminAuthFilter(properties, tokenService));
        registration.setName("adminAuthFilter");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 15);
        return registration;
    }

    /** /check 可选 API Key；默认关闭，生产建议开启。 */
    @Bean
    @ConditionalOnMissingBean(name = "checkApiKeyFilterRegistration")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FilterRegistrationBean<com.orgauth.common.web.CheckApiKeyFilter> checkApiKeyFilterRegistration(
            com.orgauth.common.web.AdminAuthProperties properties) {
        FilterRegistrationBean<com.orgauth.common.web.CheckApiKeyFilter> registration =
                new FilterRegistrationBean<>(new com.orgauth.common.web.CheckApiKeyFilter(properties));
        registration.setName("checkApiKeyFilter");
        registration.addUrlPatterns("/api/v1/check", "/api/v1/check/batch", "/api/v1/org-snapshot", "/api/v1/visible-orgs", "/api/v1/my-context");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 16);
        return registration;
    }

    /** 管理端 RBAC：dev 关闭；gateway/local 按角色拦截写操作。 */
    @Bean
    @ConditionalOnMissingBean(name = "adminRbacFilterRegistration")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FilterRegistrationBean<com.orgauth.common.web.AdminRbacFilter> adminRbacFilterRegistration(
            com.orgauth.common.web.AdminAuthProperties properties) {
        FilterRegistrationBean<com.orgauth.common.web.AdminRbacFilter> registration =
                new FilterRegistrationBean<>(new com.orgauth.common.web.AdminRbacFilter(properties));
        registration.setName("adminRbacFilter");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 17);
        return registration;
    }

    @Bean
    @ConditionalOnMissingBean(name = "tenantHeaderFilterRegistration")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FilterRegistrationBean<TenantHeaderFilter> tenantHeaderFilterRegistration() {
        FilterRegistrationBean<TenantHeaderFilter> registration =
                new FilterRegistrationBean<>(new TenantHeaderFilter());
        registration.setName("tenantHeaderFilter");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    /**
     * 内部接口 HMAC 鉴权（TD-007 快照回填 从 assign 收口到 common）。
     * 只匹配 /internal/*；密钥为空时过滤器会拒绝所有内部请求。
     */
    @Bean
    @ConditionalOnMissingBean(name = "internalAuthFilterRegistration")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public FilterRegistrationBean<InternalAuthFilter> internalAuthFilterRegistration(
            org.springframework.core.env.Environment environment) {
        String secret = environment.getProperty("orgauth.internal.token", "");
        FilterRegistrationBean<InternalAuthFilter> registration =
                new FilterRegistrationBean<>(new InternalAuthFilter(secret));
        registration.setName("internalAuthFilter");
        registration.addUrlPatterns("/internal/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        return registration;
    }

    /**
     * 切面注册。
     *
     * <p>注意 order：本 bean 的 order 由 {@link TenantRlsInterceptor#getOrder()} 固定为
     * {@code LOWEST_PRECEDENCE}，应用侧必须以 {@code @EnableTransactionManagement(order = 0)}
     * 让事务拦截器在外层。这个"一内一外"的关系是本类能生效的前提，已在切面注释中说明。
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "orgauth.tenant.rls", name = "enabled", havingValue = "true",
            matchIfMissing = true)
    public TenantRlsInterceptor tenantRlsInterceptor(JdbcTemplate jdbcTemplate,
                                                     TenantRlsProperties properties) {
        return new TenantRlsInterceptor(jdbcTemplate, properties.isFailFast());
    }

    /**
     * 生产环境启动闸门（A3）。
     *
     * <p>本 bean 的 {@code afterPropertiesSet} 在容器刷新期执行，抛异常即启动失败——
     * 这是刻意的：带着 {@code mode=dev} 上生产，等于开放了"改 header 即任意租户"的入口，
     * 比发布失败危险得多。规则与依据见 {@link ProductionSecurityGuard}。</p>
     *
     * <p>放在自动配置里而不是各服务里，是为了让三个服务（org/assign/authz）与未来新增服务
     * 都自动受同一道闸门约束，不需要逐个记得加。</p>
     */
    @Bean
    @ConditionalOnMissingBean
    public ProductionSecurityGuard productionSecurityGuard(
            org.springframework.core.env.Environment environment,
            com.orgauth.common.web.AdminAuthProperties properties) {
        return new ProductionSecurityGuard(environment, properties);
    }
}
