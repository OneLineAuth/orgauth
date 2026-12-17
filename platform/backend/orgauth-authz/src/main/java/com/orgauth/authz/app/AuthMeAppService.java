package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthMeMapper;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * 当前用户身份视图（{@code GET /api/v1/auth/me}）。
 *
 * <p>前端登录后的第一跳：决定菜单、按钮、视图切换器是否可见。
 * 没有这个接口，控制台无法确定"我是谁"，所有页面都起不来。</p>
 *
 * <p><b>字段形状按契约 §1</b>：{@code roles} / {@code views} 是<b>对象数组</b>
 * （前端要用 name 显示、用 code 判断），{@code policy_version} 是<b>数字</b>。
 * 2026-11-06 联调第一版返回的是字符串数组与字符串版本号，
 * 与前端 {@code types/auth.ts} 不一致 —— 这类偏差只有真跑前端才会发现。</p>
 */
@Service
public class AuthMeAppService {

    private final AuthMeMapper mapper;

    public AuthMeAppService(AuthMeMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public AuthMeView currentUser(String partyId) {
        return currentUser(partyId, null);
    }

    @Transactional(readOnly = true)
    public AuthMeView currentUser(String partyId, ActAsInfo actAs) {
        String tenantId = TenantContext.require();
        String partyName = mapper.selectPartyName(tenantId, partyId);
        List<RoleRef> roles = mapper.selectRoles(tenantId, partyId).stream()
                .map(row -> new RoleRef(str(row, "roleCode"), str(row, "roleName")))
                .toList();
        List<String> permissions = mapper.selectPermissionCodes(tenantId, partyId);
        List<ViewRef> views = mapper.selectViews(tenantId).stream()
                .map(row -> new ViewRef(str(row, "viewCode"), str(row, "viewName")))
                .toList();

        Integer policyVersion = mapper.selectPolicyVersion(tenantId);
        return new AuthMeView(partyId, partyName, tenantId, roles, permissions, views,
                policyVersion,
                // S5 决议 (a)：无版本历史表，当前版本即最新版本；保留 policy_version 语义不变，
                // 新增 current_policy_version 供前端做缓存失效判断（缺省时前端回退旧字段）。
                policyVersion,
                // 时间轴穿越开关：V1.0 先对所有已登录用户放开（历史只读，不会改数据）。
                // 将来若要按角色限制，在这里改为查权限位，前端无需改动。
                true,
                actAs);
    }

    /** 人员姓名（代看回显管理员原身份用）；不存在返回 null。 */
    @Transactional(readOnly = true)
    public String partyName(String partyId) {
        return mapper.selectPartyName(TenantContext.require(), partyId);
    }

    /**
     * 列别名大小写在不同驱动/配置下可能丢失，这里做一次容错取值。
     * 宁可多写两行，也不要在生产上因为一个 "rolecode" 而返回 null。
     */
    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return value == null ? null : String.valueOf(value);
    }

    public record RoleRef(String roleCode, String roleName) {
    }

    public record ViewRef(String viewCode, String viewName) {
    }

    /**
     * 身份视图。
     *
     * <p>{@code partyName} 可能为 null（人员档案未建），前端要能容忍——不编造默认值。</p>
     */
    public record AuthMeView(
            String partyId,
            String partyName,
            String tenantId,
            List<RoleRef> roles,
            List<String> permissions,
            List<ViewRef> views,
            Integer policyVersion,
            /** 当前最新策略版本（S5）；与 policyVersion 同值，但语义是"最新"而非"判定依据"。 */
            Integer currentPolicyVersion,
            boolean asOfModeAllowed,
            /**
             * 代看信息：非 null 表示本次 /auth/me 返回的是"管理员正在以某人身份查看"。
             * 此时 party_id/roles/permissions 全部是目标人员的真实身份与权限，
             * 管理员原身份只在这里回显，供"回到管理员"使用。
             */
            ActAsInfo actAs
    ) {
    }

    /**
     * 管理员代看回显。
     *
     * @param adminPartyId     发起代看的管理员 party
     * @param adminPartyName   管理员姓名
     * @param partyId          当前展示的身份（目标人员）
     * @param partyName        目标人员姓名
     * @param primaryOrgUnitId 目标人员主部门组织 ID（名称由前端组织树映射）
     */
    public record ActAsInfo(String adminPartyId, String adminPartyName,
                            String partyId, String partyName, String primaryOrgUnitId) {
    }
}
