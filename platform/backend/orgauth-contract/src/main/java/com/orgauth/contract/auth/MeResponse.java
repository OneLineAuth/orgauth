package com.orgauth.contract.auth;

import java.util.List;

/**
 * 当前用户与权限上下文（GET/POST /api/v1/auth/me）—— 契约 §1 冻结。
 *
 * <p>{@code policy_version} <b>必须返回</b>：前端菜单缓存与 SDK 快照对账都以它为版本键。
 * 缺了它，权限变更后前端会一直用旧菜单，且没有任何办法判断"我该刷新了"（冻结包 B8）。
 *
 * <p>为什么 roles / views 用对象数组而不是字符串数组：
 * 菜单渲染需要 role_name / view_name；只给 code 会逼前端再查一次字典接口。
 * permissions 给字符串（'org:read'）：它本身就是判定用的最终 key，前端只做 has 判断。
 */
public record MeResponse(
        String partyId,
        String partyName,
        String tenantId,
        List<RoleRef> roles,
        List<String> permissions,
        List<ViewRef> views,
        long policyVersion,
        /**
         * 当前最新策略版本（S5 决议）。前端缓存失效与 SDK 快照对账改用此字段；
         * 过渡期允许缺省，消费方回退到 {@code policyVersion}。
         */
        long currentPolicyVersion,
        /** 是否允许使用时间轴（as_of 查询）。默认 true；审计受限账号可能为 false。 */
        boolean asOfModeAllowed
) {

    public record RoleRef(String roleCode, String roleName) {
    }

    public record ViewRef(String viewCode, String viewName) {
    }
}
