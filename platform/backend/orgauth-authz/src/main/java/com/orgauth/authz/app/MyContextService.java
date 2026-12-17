package com.orgauth.authz.app;

import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 面向客户系统的只读“我的上下文”。
 *
 * <p>普通员工不登录OrgAuth，由客户系统用自己的登录态确认 party_id 后调用本接口，
 * 再把结果渲染到客户门户；OrgAuth不新增员工账号/IAM。</p>
 */
@Service
public class MyContextService {

    private final AuthMeAppService authMe;
    private final VisibleOrgsService visibleOrgs;

    public MyContextService(AuthMeAppService authMe, VisibleOrgsService visibleOrgs) {
        this.authMe = authMe;
        this.visibleOrgs = visibleOrgs;
    }

    @Transactional(readOnly = true)
    public Result context(String partyId, String action, String viewCode) {
        String view = (viewCode == null || viewCode.isBlank()) ? "ADMIN" : viewCode.trim();
        AuthMeAppService.AuthMeView me = authMe.currentUser(partyId);
        VisibleOrgsService.Result scope = visibleOrgs.visible(partyId, action, view);
        List<String> roleCodes = me.roles().stream()
                .map(AuthMeAppService.RoleRef::roleCode).toList();
        return new Result(me.partyId(), me.partyName(), me.tenantId(), roleCodes,
                me.permissions(), view, scope.orgUnitIds(), scope.count(), scope.reason(),
                String.valueOf(me.policyVersion()));
    }

    public record Result(
            String partyId,
            String partyName,
            String tenantId,
            List<String> roleCodes,
            List<String> permissions,
            String viewCode,
            List<String> visibleOrgIds,
            int visibleOrgCount,
            String scopeReason,
            String policyVersion
    ) {
    }
}
