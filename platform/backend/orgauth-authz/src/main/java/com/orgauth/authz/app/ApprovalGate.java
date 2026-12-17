package com.orgauth.authz.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.ToolRegistryMapper;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 审批闸门（审批闸门 / 3b，契约 §5.2 / §5.3）：判定"这次 ALLOW 是否要先走人工审批"。
 *
 * <p><b>它是唯一知道"审批"这件事的组件</b>；判定内核仍然只认授权。
 * 批准后重新 `/check` 时，闸门在这里看到"覆盖同一指纹 + 同一参数摘要"的有效已批工单，
 * 于是不再拦——动作本身早已由主体自己的角色授权（闸门只在 ALLOW 出口触发）。</p>
 *
 * <p><b>为什么查不到风险级别就"不需要审批"</b>：审批是**加严措施**，不是安全边界；
 * 真正的边界是 ALLOW/DENY 与隔离闸门。把"工具没登记"变成拒绝会让存量工具全部不可用。</p>
 */
@Service
public class ApprovalGate {

    /** 第一版只认这一个级别（契约 §5.2「适用」）。 */
    static final String RISK_HIGH = "HIGH";
    private static final String TOOL_ACTION_PREFIX = "tool:";

    private final ToolRegistryMapper toolRegistryMapper;
    private final ApprovalTicketService ticketService;
    private final ObjectMapper objectMapper;

    public ApprovalGate(ToolRegistryMapper toolRegistryMapper, ApprovalTicketService ticketService,
                        ObjectMapper objectMapper) {
        this.toolRegistryMapper = toolRegistryMapper;
        this.ticketService = ticketService;
        this.objectMapper = objectMapper;
    }

    /**
     * 闸门结果。
     *
     * @param required  是否需要审批（false 时其余字段为 null）
     * @param riskLevel 触发审批的风险级别
     */
    public record Result(boolean required, String riskLevel, String ticketId, Instant expiresAt) {

        static Result notRequired() {
            return new Result(false, null, null, null);
        }
    }

    /**
     * 评估一次判定是否需要审批。
     *
     * @param request          判定请求（用 {@code action} 与 {@code resource.id} 定位工具）
     * @param subjectPartyId   判定主体（Agent 场景下是 Agent 自己）
     * @param agentId          Agent 主体（普通请求为 null）
     * @param onBehalfOf       被代表的人（普通请求为 null）
     * @param grants           本次命中的授权（用于确定性选 {@code grant_role_id}）
     * @param rowFilters       建单时判定的范围（**只做审计快照**，不参与判定）
     * @param paramConstraints 建单时的参数约束（同上）
     */
    public Result evaluate(String tenantId, CheckDtos.Request request, String subjectPartyId,
                           String agentId, String onBehalfOf, List<AuthzGrantRow> grants,
                           List<CheckDtos.RowFilter> rowFilters,
                           List<CheckDtos.ParamConstraint> paramConstraints) {
        if (request == null || request.action() == null
                || !request.action().startsWith(TOOL_ACTION_PREFIX)) {
            return Result.notRequired();
        }
        String toolName = request.resource() == null ? null : request.resource().id();
        if (toolName == null || toolName.isBlank()) {
            return Result.notRequired();
        }
        String riskLevel = toolRegistryMapper.selectRiskLevel(tenantId, toolName);
        if (riskLevel == null || !RISK_HIGH.equalsIgnoreCase(riskLevel)) {
            return Result.notRequired();
        }

        Map<String, String> attrs = request.resource().contextAttributes();
        String orgId = attrs == null ? null : attrs.get("org_id");
        String paramDigest = ApprovalTicketService.paramDigest(attrs);

        ApprovalTicketService.Request ticketRequest = new ApprovalTicketService.Request(
                TenantContext.require(), subjectPartyId, agentId, onBehalfOf,
                request.action(), request.resource().type(), toolName, orgId, RISK_HIGH,
                paramDigest, pickGrantRoleId(grants), toJson(rowFilters), toJson(paramConstraints));

        // 已批准过"这同一件事"（指纹 + 参数摘要都相等）→ 不再要求审批。
        // 范围不从这里取：交给判定内核按当前组织与授权重算（契约 §5.3.6-1）。
        if (ticketService.hasApproved(tenantId, ApprovalTicketService.fingerprint(ticketRequest),
                paramDigest)) {
            return Result.notRequired();
        }

        ApprovalTicketService.Ticket ticket = ticketService.findOrCreate(ticketRequest);
        if (ticket == null) {
            // 建单失败且读不到已有单：不能"没有工单也放行"——那等于绕过审批。
            return new Result(true, RISK_HIGH, null, null);
        }
        return new Result(true, RISK_HIGH, ticket.ticketId(), ticket.expiresAt());
    }

    /**
     * 确定性选法（契约 §5.3.6）：取 {@code role_id} 字典序最小者。
     *
     * <p>命中的授权都已经是"该 permission 可用"的，所以"使该动作可用"这一条由查询保证；
     * 剩下的只在多个之间挑一个稳定的——字典序最小与行顺序无关，可复现。</p>
     */
    static String pickGrantRoleId(List<AuthzGrantRow> grants) {
        if (grants == null || grants.isEmpty()) {
            return null;
        }
        TreeSet<String> roleIds = new TreeSet<>();
        for (AuthzGrantRow grant : grants) {
            if (grant != null && grant.getRoleId() != null && !grant.getRoleId().isBlank()) {
                roleIds.add(grant.getRoleId());
            }
        }
        return roleIds.isEmpty() ? null : roleIds.first();
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            // 快照只是审计用，序列化失败不该阻断判定；置 null 并在库里留空。
            return null;
        }
    }

    /** 便于测试：返回空列表而不是 null。 */
    static List<AuthzGrantRow> safeGrants(List<AuthzGrantRow> grants) {
        return grants == null ? new ArrayList<>() : grants;
    }
}
