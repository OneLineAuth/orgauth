package com.orgauth.contract.authz;

/**
 * 鉴权判定请求（POST /api/v1/check）—— 架构 §6.1 + 契约 §7。
 *
 * <p>安全约束：必须 OAuth2 Client Credentials，principal.party_id 由令牌换得，
 * 严禁调用方在请求体里"自证我是谁"却又不带令牌（否则任何调用方都能冒充任意人）。
 *
 * <p>action 格式为 {@code '<resource_code>:<action>'}，如 'order:delete'。
 * 权限项在 DDL 里就是按 resource_type + action_list 组织的，这里保持同一形状，
 * 避免引擎内部再做一次字符串拆分/拼装。
 */
public record CheckRequest(
        String tenantId,
        CheckPrincipal principal,
        String action,
        CheckResource resource,
        AuthzContext context
) {

    public record CheckPrincipal(
            /** 由令牌换得的 party_id；不由调用方自由填写。 */
            String partyId
    ) {
    }
}
