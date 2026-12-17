package com.orgauth.authz.api;

import com.orgauth.authz.app.ActAsContext;
import com.orgauth.authz.app.ActAsService;
import com.orgauth.authz.app.AuthMeAppService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.ActorContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前用户身份视图。
 *
 * <p><b>身份从哪来</b>：生产环境由网关校验 OAuth2 token 后注入身份头；
 * 骨架期的临时手段是 {@code X-Actor-Id}（与其它服务的 dev shim 一致）。
 * 两者都为空时返回 400，而不是"随便给个默认用户"——那会让越权变得无法察觉。</p>
 *
 * <p>管理员代看生效时，{@code ActAsContextFilter} 已把 {@code ActorContext} 换成
 * 目标人员，因此这里返回的是目标人员的真实角色/权限；管理员原身份只在
 * {@code act_as} 块回显，供顶部"回到管理员"使用。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/auth", produces = "application/json;charset=UTF-8")
public class AuthMeController {

    private final AuthMeAppService appService;
    private final ActAsService actAsService;

    public AuthMeController(AuthMeAppService appService, ActAsService actAsService) {
        this.appService = appService;
        this.actAsService = actAsService;
    }

    @GetMapping("/me")
    public ApiResponse<AuthMeAppService.AuthMeView> me(
            @RequestHeader(value = "X-Actor-Id", required = false) String actorId) {
        // 优先用过滤器从 Token/网关注入的上下文；header 仅作为 dev fallback
        String partyId = ActorContext.current();
        if (partyId == null || partyId.isBlank() || ActorContext.ANONYMOUS.equals(partyId)) {
            partyId = actorId;
        }
        if (partyId == null || partyId.isBlank() || ActorContext.ANONYMOUS.equals(partyId)) {
            throw new BizException(KernelErrorCode.UNAUTHORIZED,
                    "无法确定当前用户：缺少认证上下文");
        }

        ActAsContext.ActAsSession session = ActAsContext.current();
        AuthMeAppService.ActAsInfo actAs = null;
        if (session != null) {
            actAs = new AuthMeAppService.ActAsInfo(
                    session.adminPartyId(),
                    appService.partyName(session.adminPartyId()),
                    partyId,
                    appService.partyName(partyId),
                    actAsService.primaryOrgUnitId(partyId));
        }
        return ApiResponse.ok(appService.currentUser(partyId, actAs));
    }
}
