package com.orgauth.authz.api;

import com.orgauth.authz.app.RoleAdminAppService;
import com.orgauth.authz.app.RoleImpactAppService;
import com.orgauth.authz.app.RoleLifecycleAppService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.time.TimeParams;
import com.orgauth.contract.common.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/**
 * 角色管理接口：列表 / 详情 / 停用，以及原有的授权关系读写。
 *
 * <p>角色列表从 {@code /auth/me} 迁出后由控制台直接查本域，避免"只有我拥有的角色"。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/roles", produces = "application/json;charset=UTF-8")
public class RoleAdminController {

    private final RoleAdminAppService appService;
    private final RoleImpactAppService impactAppService;
    private final RoleLifecycleAppService lifecycleAppService;

    public RoleAdminController(RoleAdminAppService appService, RoleImpactAppService impactAppService,
                               RoleLifecycleAppService lifecycleAppService) {
        this.appService = appService;
        this.impactAppService = impactAppService;
        this.lifecycleAppService = lifecycleAppService;
    }

    /**
     * 租户内角色列表（分页）。
     *
     * @param keyword    匹配 role_code / role_name，可空
     * @param activeOnly 只看启用角色，默认 false（参数名 active_only）
     * @param page       从 1 开始，默认 1
     * @param size       默认 20，上限 100（服务层收口）
     */
    @GetMapping
    public ApiResponse<PageResult<RoleAdminAppService.RoleListItem>> listRoles(
            @RequestParam(required = false) String keyword,
            @RequestParam(name = "active_only", defaultValue = "false") boolean activeOnly,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(appService.listRoles(keyword, activeOnly, page, size));
    }

    /**
     * 创建角色：默认启用，不自动授予任何权限。
     *
     * <p>错误码：编码不匹配 {@code ^[A-Z][A-Z0-9_]*$} 或 scope_type 非法 → 400；
     * 编码重复（含已停用角色占用）→ 409 {@code TS-ROLE-1002}。</p>
     */
    @PostMapping(consumes = "application/json")
    public ApiResponse<RoleLifecycleAppService.RoleCreateResult> createRole(
            @Valid @RequestBody CreateRoleRequest request) {
        return ApiResponse.ok(lifecycleAppService.create(
                request.roleCode(), request.roleName(), request.scopeType()));
    }

    /**
     * 复制角色：基础字段 + 当前生效的权限与范围策略（不复制历史版本，不复制分配关系）。
     *
     * <p>错误码：源角色不存在 → 404；新编码非法 → 400；新编码重复 → 409 {@code TS-ROLE-1002}。</p>
     */
    @PostMapping(value = "/{roleCode}/duplicate", consumes = "application/json")
    public ApiResponse<RoleLifecycleAppService.RoleDuplicateResult> duplicateRole(
            @PathVariable String roleCode,
            @Valid @RequestBody DuplicateRoleRequest request) {
        return ApiResponse.ok(lifecycleAppService.duplicate(
                roleCode, request.roleCode(), request.roleName()));
    }

    /** 角色详情：基础字段 + 当前权限数量 + 当前分配数。 */
    @GetMapping("/{roleCode}")
    public ApiResponse<RoleAdminAppService.RoleDetail> roleDetail(@PathVariable String roleCode) {
        return ApiResponse.ok(appService.roleDetail(roleCode));
    }

    /**
     * 停用角色（不物理删除）。
     *
     * <p>存在未闭合的 role_assignment 时返回 409 {@code TS-ROLE-1001}，
     * {@code data.assignment_count} 给出待回收数量。</p>
     */
    @PostMapping("/{roleCode}/disable")
    public ApiResponse<RoleAdminAppService.RoleDisableResult> disableRole(@PathVariable String roleCode) {
        return ApiResponse.ok(appService.disableRole(roleCode));
    }

    /**
     * 角色影响预览（只读）：人数 / 组织节点数 / 权限数 / 孤儿策略数。
     *
     * <p>只读 authz 自有快照，不跨 schema。快照缺数据时对应指标为 {@code null}，
     * 由 {@code limitations} 说明缺什么。</p>
     */
    @GetMapping("/{roleCode}/impact")
    public ApiResponse<RoleImpactAppService.RoleImpactView> roleImpact(@PathVariable String roleCode) {
        return ApiResponse.ok(impactAppService.impact(roleCode));
    }

    /** 角色的权限配置（全量权限 + 已授予标记 + 数据范围策略）。 */
    @GetMapping("/{roleCode}/permissions")
    public ApiResponse<RoleAdminAppService.RolePermissionView> rolePermissions(@PathVariable String roleCode) {
        return ApiResponse.ok(appService.rolePermissions(roleCode));
    }

    /** 回收角色权限（闭合关系，不物理删除；同样递增 policy_version）。 */
    @DeleteMapping("/{roleCode}/permissions/{permissionCode}")
    public ApiResponse<Map<String, String>> revokePermission(@PathVariable String roleCode,
                                                             @PathVariable String permissionCode) {
        appService.revokePermission(roleCode, permissionCode, null);
        return ApiResponse.ok(Map.of("role_code", roleCode, "permission_code", permissionCode,
                "revoked", "true"));
    }

    /** 给角色授予一个功能权限（会递增 policy_version）。 */
    @PostMapping(value = "/{roleCode}/permissions", consumes = "application/json")
    public ApiResponse<Map<String, String>> grantPermission(
            @PathVariable String roleCode,
            @Valid @RequestBody GrantPermissionRequest request) {
        String id = appService.grantPermission(roleCode, request.permissionCode(), request.effectiveFrom());
        return ApiResponse.ok(Map.of("role_permission_id", id, "role_code", roleCode));
    }

    /**
     * 把角色授予某个载体（任职 / 虚拟成员 / 岗位）。
     *
     * <p>{@code confirmed} 仅对 POSITION 载体的大规模在岗生效：在岗人数 ≥
     * {@code RoleAdminAppService.POSITION_CONFIRM_THRESHOLD} 时，缺省/ false 返回 409
     * {@code TS-ROLE-1003}，前端必须先展示影响预览再带 true 重试。ASSIGNMENT 忽略该字段。</p>
     */
    @PostMapping(value = "/{roleCode}/assignments", consumes = "application/json")
    public ApiResponse<Map<String, String>> assignRole(
            @PathVariable String roleCode,
            @Valid @RequestBody AssignRoleRequest request) {
        String id = appService.assignRole(roleCode, request.carrierType(), request.carrierId(),
                request.effectiveFrom(), Boolean.TRUE.equals(request.confirmed()));
        return ApiResponse.ok(Map.of("role_assignment_id", id, "role_code", roleCode));
    }

    /**
     * 角色的分配关系列表（分页）。
     *
     * <p>默认只返回当前可用（未回收且未到期），{@code includeHistory=true} 才带已闭合的行。
     * 状态：{@code EFFECTIVE / PENDING / EXPIRED}。</p>
     */
    @GetMapping("/{roleCode}/assignments")
    public ApiResponse<PageResult<RoleAdminAppService.RoleAssignmentItem>> listAssignments(
            @PathVariable String roleCode,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "false") boolean includeHistory,
            @RequestParam(name = "carrier_type", required = false) String carrierType,
            @RequestParam(name = "as_of", required = false) String asOf,
            @RequestParam(name = "as_known_at", required = false) String asKnownAt) {
        // 历史时点下 includeHistory 失效：时点窗口本身就是"取哪一版"的答案。
        return ApiResponse.ok(appService.listRoleAssignments(
                roleCode, carrierType, includeHistory, page, size,
                TimeParams.parseOptional(asOf), TimeParams.parseOptional(asKnownAt)));
    }

    /**
     * 回收角色分配：闭合关系（不物理删除），同事务递增 policy_version。
     *
     * <p>幂等：已闭合再回收返回 200 且 {@code already_closed=true}；
     * 不存在或不属于该 roleCode 均为 404（不泄露）。</p>
     */
    @DeleteMapping("/{roleCode}/assignments/{assignmentId}")
    public ApiResponse<RoleAdminAppService.RoleAssignmentRevokeResult> revokeAssignment(
            @PathVariable String roleCode,
            @PathVariable String assignmentId) {
        return ApiResponse.ok(appService.revokeRoleAssignment(roleCode, assignmentId));
    }

    public record GrantPermissionRequest(@NotBlank String permissionCode, Instant effectiveFrom) {
    }

    public record CreateRoleRequest(@NotBlank String roleCode, @NotBlank String roleName,
                                    @NotBlank String scopeType) {
    }

    public record DuplicateRoleRequest(@NotBlank String roleCode, @NotBlank String roleName) {
    }

    public record AssignRoleRequest(@NotBlank String carrierType, @NotBlank String carrierId,
                                    Instant effectiveFrom,
                                    /** POSITION 载体大规模在岗时的显式二次确认标记；其他载体忽略。 */
                                    Boolean confirmed) {
    }
}
