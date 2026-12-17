package com.orgauth.authz.api;

import com.orgauth.authz.app.ActAsContext;
import com.orgauth.authz.app.ActAsService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.AuthErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.web.AdminAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员"切换查看身份"（Act as）。
 *
 * <p>三个动作：读取可选人员、切换到某人、回到管理员。切换本身只产生一条
 * {@code ACT_AS_SWITCH} 审计；真正的按身份判定由后续请求带上 {@code X-Act-As}
 * 头完成，服务端不保存"当前代看身份"（无 cookie、无服务端会话）。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/auth/act-as", produces = "application/json;charset=UTF-8")
public class ActAsController {

    private final ActAsService service;

    public ActAsController(ActAsService service) {
        this.service = service;
    }

    /** 选择器数据；开关关闭时返回 {@code enabled=false}，前端据此隐藏入口。 */
    @GetMapping
    public ApiResponse<ActAsService.Candidates> candidates(HttpServletRequest request) {
        String admin = requireAdmin(request);
        ActAsContext.ActAsSession session = ActAsContext.current();
        ActAsService.Candidates base = service.candidates(admin);
        return ApiResponse.ok(new ActAsService.Candidates(
                base.enabled(), base.candidates(), base.adminPartyId(),
                session == null ? null : session.targetPartyId()));
    }

    /** 切换到目标人员并记 {@code ACT_AS_SWITCH / ENTER}。 */
    @PostMapping(consumes = "application/json")
    public ApiResponse<ActAsService.SwitchResult> enter(@Valid @RequestBody EnterRequest body,
                                                        HttpServletRequest request) {
        String admin = requireAdmin(request);
        String target = body == null ? null : body.partyId();
        if (target == null || target.isBlank()) {
            throw new BizException(AuthErrorCode.FORBIDDEN, "party_id 不能为空");
        }
        return ApiResponse.ok(service.switchAndAudit(
                admin, admin, target.trim(), "ENTER", sourceIp(request)));
    }

    /** 回到管理员并记 {@code ACT_AS_SWITCH / EXIT}。 */
    @DeleteMapping
    public ApiResponse<ActAsService.SwitchResult> exit(
            @RequestParam(value = "from_party_id", required = false) String fromPartyId,
            HttpServletRequest request) {
        String admin = requireAdmin(request);
        String from = fromPartyId == null || fromPartyId.isBlank()
                ? admin : fromPartyId.trim();
        return ApiResponse.ok(service.switchAndAudit(
                admin, from, admin, "EXIT", sourceIp(request)));
    }

    private static String requireAdmin(HttpServletRequest request) {
        String role = AdminAuthFilter.roleOf(request);
        if (!AdminAuthFilter.isActAsAdminRole(role)) {
            throw new BizException(AuthErrorCode.FORBIDDEN, "只有管理员可以使用身份切换");
        }
        String admin = ActorContext.current();
        if (admin == null || admin.isBlank() || ActorContext.ANONYMOUS.equals(admin)) {
            throw new BizException(AuthErrorCode.NOT_AUTHENTICATED, "无法确定当前管理员身份");
        }
        return admin;
    }

    private static String sourceIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        return request.getRemoteAddr();
    }

    public record EnterRequest(@NotBlank(message = "party_id 不能为空") String partyId) {
    }
}
