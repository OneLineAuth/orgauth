package com.orgauth.authz.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.LicenseErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.spi.LicensePort;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.web.AdminAuthProperties;
import com.orgauth.common.web.AdminTokenService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * 本地管理员 fallback 登录。
 *
 * <p>只在 orgauth.admin.auth.mode=local 时启用；默认关闭。
 * 凭据来自环境变量，不落库；适合无 IdP、POC、air-gap。</p>
 *
 * <p>另有演示环境「一键登录」（{@code POST /api/v1/auth/demo-login}）：不发口令，
 * 直接以部署配置的本地管理员身份登录；仅在
 * {@code ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED=true} 时可用，默认关闭，
 * 仅供公开体验站使用，客户生产环境必须关闭。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/auth", produces = "application/json;charset=UTF-8")
public class LocalAdminAuthController {

    private final AdminAuthProperties properties;
    private final AdminTokenService tokenService;
    private final AuditTrail auditTrail;
    /** 开源核心只依赖端口；社区版 allow-all，商业版由自己的 AutoConfiguration 提供。 */
    private final LicensePort licensePort;

    public LocalAdminAuthController(AdminAuthProperties properties, AdminTokenService tokenService,
                                    AuditTrail auditTrail, LicensePort licensePort) {
        this.properties = properties;
        this.tokenService = tokenService;
        this.auditTrail = auditTrail;
        this.licensePort = licensePort;
    }

    @PostMapping(value = "/login", consumes = "application/json")
    public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        requireLocalConfigured();

        boolean ok = constantTimeEquals(request.username(), properties.getLocalUsername())
                && constantTimeEquals(request.password(), properties.getLocalPassword());
        if (!ok) {
            audit(false, "用户名或密码错误", false);
            throw new BizException(KernelErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }

        return issueToken(false);
    }

    /**
     * 演示环境一键登录：不发口令，直接以本地管理员身份登录。
     *
     * <p>仅当开关开启且本地管理员凭据齐备时可用；关闭时返回 400「一键登录未启用」。
     * 审计记录带 {@code demo=true}，与账号密码登录可区分。</p>
     */
    @PostMapping(value = "/demo-login")
    public ApiResponse<LoginResponse> demoLogin() {
        requireLocalConfigured();
        if (!properties.isDemoLoginEnabled()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "一键登录未启用");
        }
        return issueToken(true);
    }

    private void requireLocalConfigured() {
        if (!"local".equalsIgnoreCase(properties.getMode())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "本地管理员登录未启用");
        }
        if (isBlank(properties.getLocalUsername()) || isBlank(properties.getLocalPassword())
                || isBlank(properties.getLocalTenant()) || isBlank(properties.getLocalParty())) {
            throw new BizException(KernelErrorCode.UNAUTHORIZED, "本地管理员 fallback 未配置");
        }
    }

    private ApiResponse<LoginResponse> issueToken(boolean demo) {
        long ttl = properties.getTokenTtlSeconds() <= 0 ? 1800 : properties.getTokenTtlSeconds();
        LicensePort.LoginOutcome decision = licensePort.decideLogin(properties.getLocalTenant(),
                properties.getLocalParty());
        if (!decision.allowed()) {
            // 用户数上限：拒绝新登录；已在线会话由商业版 Gate 按席位 TTL 继续放行
            throw new BizException(LicenseErrorCode.USER_LIMIT, decision.reason());
        }
        LicensePort.StatusView licenseView = licensePort.status();
        // 社区版不改变既有登录响应：license 键保持完全消失（NON_NULL）。
        if (licenseView != null && "COMMUNITY".equals(licenseView.mode())) {
            licenseView = null;
        }
        String token = tokenService.issue(properties.getLocalTenant(), properties.getLocalParty(),
                properties.getLocalRole(), ttl);
        audit(true, null, demo);
        return ApiResponse.ok(new LoginResponse(token, "Bearer", ttl,
                properties.getLocalTenant(), properties.getLocalParty(), properties.getLocalRole(),
                licenseView));
    }

    private void audit(boolean success, String reason, boolean demo) {
        String tenant = properties.getLocalTenant();
        if (isBlank(tenant)) return;
        TenantContext.set(tenant);
        ActorContext.set(success ? properties.getLocalParty() : "ANONYMOUS");
        try {
            auditTrail.record(success ? "ADMIN_LOGIN_SUCCESS" : "ADMIN_LOGIN_FAILED", "ADMIN", tenant,
                    null, null, AuditTrail.diff("mode", "local", "demo", demo,
                            "reason", reason == null ? "" : reason));
        } catch (Exception ignored) {
            // 登录审计失败不能阻止登录；审计队列/DB 问题由监控发现
        } finally {
            ActorContext.clear();
            TenantContext.clear();
        }
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return java.security.MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public record LoginRequest(
            @NotBlank(message = "用户名不能为空") String username,
            @NotBlank(message = "密码不能为空") String password
    ) {
    }

    public record LoginResponse(
            String accessToken,
            String tokenType,
            long expiresIn,
            String tenantId,
            String partyId,
            String role,
            /*
             * ADR-020：关闭 license 时为 null；@JsonInclude(NON_NULL) 保证该键完全不出现，
             * 登录响应与引入 license 前逐字一致（全局 default-property-inclusion=always 也不受影响）。
             */
            @JsonInclude(JsonInclude.Include.NON_NULL) LicensePort.StatusView license
    ) {
        /** 兼容原有 6 参数构造（测试/旧调用方）。 */
        public LoginResponse(String accessToken, String tokenType, long expiresIn,
                             String tenantId, String partyId, String role) {
            this(accessToken, tokenType, expiresIn, tenantId, partyId, role, null);
        }
    }
}
