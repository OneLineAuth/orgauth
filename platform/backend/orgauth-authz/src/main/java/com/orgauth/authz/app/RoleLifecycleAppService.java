package com.orgauth.authz.app;

import com.orgauth.authz.domain.RolePermission;
import com.orgauth.authz.domain.RolePermissionRepository;
import com.orgauth.authz.domain.RoleScopePolicy;
import com.orgauth.authz.domain.RoleScopePolicyRepository;
import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.RoleLifecycleMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.RoleErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 角色生命周期（E4）：创建角色 / 复制角色。
 *
 * <p>列表、详情、停用已在 {@link RoleAdminAppService}，本类不重复实现。</p>
 *
 * <p><b>复制语义</b>：只复制源角色<b>当前生效</b>的 {@code role_permission} 与
 * {@code role_scope_policy} 热行（{@code transaction_to} 与 {@code valid_to} 均未闭合），
 * 历史版本不搬家——复制是"以今天生效的配置为模板"，不是"克隆版本链"。新角色默认启用，
 * 不复制分配关系（角色授予谁由业务另行决定）。</p>
 *
 * <p><b>时态表写入</b>：两个关系表都是双时态表，写入一律走
 * {@link RolePermissionRepository#insert} / {@link RoleScopePolicyRepository#insert}，
 * 由内核模板统一填写 valid/transaction 四轴，禁止手写 INSERT。</p>
 */
@Service
public class RoleLifecycleAppService {

    /** 角色编码约定：大写字母开头，后续只允许大写字母、数字、下划线。 */
    static final Pattern ROLE_CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]*$");

    /** 与 DDL {@code ck_role_scope_type} 保持一致。 */
    static final Set<String> SCOPE_TYPES = Set.of("GLOBAL", "ORG", "VIRTUAL_ORG");

    private static final int MAX_ROLE_CODE_LENGTH = 64;
    private static final int MAX_ROLE_NAME_LENGTH = 200;

    private final RoleAdminMapper roleAdminMapper;
    private final RoleLifecycleMapper lifecycleMapper;
    private final RolePermissionRepository rolePermissionRepository;
    private final RoleScopePolicyRepository roleScopePolicyRepository;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final AuditTrail auditTrail;

    public RoleLifecycleAppService(RoleAdminMapper roleAdminMapper,
                                   RoleLifecycleMapper lifecycleMapper,
                                   RolePermissionRepository rolePermissionRepository,
                                   RoleScopePolicyRepository roleScopePolicyRepository,
                                   IdGenerator idGenerator, ClockProvider clock,
                                   AuditTrail auditTrail) {
        this.roleAdminMapper = roleAdminMapper;
        this.lifecycleMapper = lifecycleMapper;
        this.rolePermissionRepository = rolePermissionRepository;
        this.roleScopePolicyRepository = roleScopePolicyRepository;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.auditTrail = auditTrail;
    }

    /**
     * 创建角色：默认启用，不自动授予任何权限。
     *
     * <p>编码重复（含已停用角色占用的编码）返回 409 {@code TS-ROLE-1002}：
     * 唯一约束 {@code uk_role} 是永久约束，软删不释放编码。</p>
     */
    @Transactional
    public RoleCreateResult create(String roleCode, String roleName, String scopeType) {
        String tenantId = TenantContext.require();
        String code = requireRoleCode(roleCode);
        String name = requireRoleName(roleName);
        String scope = requireScopeType(scopeType);

        requireCodeAvailable(tenantId, code);

        Instant now = clock.now();
        String actorId = ActorContext.current();
        String roleId = idGenerator.nextId();

        lifecycleMapper.insertRole(roleId, tenantId, code, name, scope, actorId, now);
        // 新建角色不自动授予权限，也不递增 policy_version：
        // 没有权限/分配的空角色不会改变任何主体的判定结果。
        auditTrail.record("ROLE_CREATE", "ROLE", roleId, null,
                Map.of("role_code", code, "role_name", name, "scope_type", scope, "is_active", true),
                AuditTrail.diff("role_code", code, "role_name", name,
                        "scope_type", scope, "is_active", true));

        return new RoleCreateResult(code, name, scope, true, 0, 0);
    }

    /**
     * 复制角色：{@code role} 基础字段 + 当前生效的权限与范围策略。
     *
     * <p>源角色不存在（含租户内按角色编码查不到）返回 404；
     * 新编码同样走正则与唯一性校验。</p>
     *
     * <p>复制产生了新的授权关系，必须同事务递增 {@code tenant.policy_version}：
     * 不递增会让 SDK 继续按旧快照判定，而新角色的授权永远不会生效。</p>
     */
    @Transactional
    public RoleDuplicateResult duplicate(String sourceRoleCode, String newRoleCode, String newRoleName) {
        String tenantId = TenantContext.require();
        String code = requireRoleCode(newRoleCode);
        String name = requireRoleName(newRoleName);

        Map<String, Object> source = roleAdminMapper.selectRoleDetail(tenantId, sourceRoleCode);
        if (source == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "源角色不存在：" + sourceRoleCode);
        }
        String sourceRoleId = str(source, "roleId");
        String scopeType = str(source, "scopeType");

        requireCodeAvailable(tenantId, code);

        List<String> permissionIds = lifecycleMapper.selectCurrentPermissionIds(tenantId, sourceRoleId);
        List<Map<String, Object>> scopePolicies =
                lifecycleMapper.selectCurrentScopePolicies(tenantId, sourceRoleId);

        Instant now = clock.now();
        String actorId = ActorContext.current();
        String newRoleId = idGenerator.nextId();

        lifecycleMapper.insertRole(newRoleId, tenantId, code, name, scopeType, actorId, now);

        for (String permissionId : permissionIds) {
            rolePermissionRepository.insert(
                    RolePermission.create(idGenerator.nextId(), newRoleId, permissionId), now);
        }
        for (Map<String, Object> policy : scopePolicies) {
            roleScopePolicyRepository.insert(
                    RoleScopePolicy.create(idGenerator.nextId(), newRoleId,
                            str(policy, "policyId"), str(policy, "permissionId")), now);
        }

        roleAdminMapper.bumpPolicyVersion(tenantId, actorId, now);
        auditTrail.record("ROLE_DUPLICATE", "ROLE", newRoleId, null,
                Map.of("role_code", code, "role_name", name, "scope_type", scopeType,
                        "source_role_code", sourceRoleCode,
                        "permission_count", permissionIds.size(),
                        "scope_policy_count", scopePolicies.size()),
                AuditTrail.diff("role_code", code, "source_role_code", sourceRoleCode,
                        "permission_count", permissionIds.size(),
                        "scope_policy_count", scopePolicies.size()));

        return new RoleDuplicateResult(code, name, scopeType, sourceRoleCode,
                permissionIds.size(), scopePolicies.size());
    }

    private void requireCodeAvailable(String tenantId, String code) {
        if (lifecycleMapper.countRoleByCode(tenantId, code) > 0) {
            throw BizException.withData(RoleErrorCode.ROLE_CODE_DUPLICATE,
                    "角色编码已存在：" + code,
                    Map.of("conflict_field", "role_code", "existing_code", code));
        }
    }

    private static String requireRoleCode(String raw) {
        String code = raw == null ? null : raw.trim();
        if (code == null || code.isEmpty() || code.length() > MAX_ROLE_CODE_LENGTH
                || !ROLE_CODE_PATTERN.matcher(code).matches()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "role_code 必须匹配 " + ROLE_CODE_PATTERN.pattern() + " 且长度不超过 "
                            + MAX_ROLE_CODE_LENGTH + "：" + raw);
        }
        return code;
    }

    private static String requireRoleName(String raw) {
        String name = raw == null ? null : raw.trim();
        if (name == null || name.isEmpty() || name.length() > MAX_ROLE_NAME_LENGTH) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "role_name 不能为空且长度不超过 " + MAX_ROLE_NAME_LENGTH);
        }
        return name;
    }

    private static String requireScopeType(String raw) {
        String scope = raw == null ? null : raw.trim();
        if (scope == null || !SCOPE_TYPES.contains(scope)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "scope_type 只允许 GLOBAL / ORG / VIRTUAL_ORG：" + raw);
        }
        return scope;
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return value == null ? null : String.valueOf(value);
    }

    /** 创建结果：{@code permissionCount} 恒为 0，显式表达"不自动授权"。 */
    public record RoleCreateResult(String roleCode, String roleName, String scopeType,
                                   boolean isActive, int permissionCount, int scopePolicyCount) {
    }

    /** 复制结果：计数即实际复制过去的热行数，便于验收"与源角色一致"。 */
    public record RoleDuplicateResult(String roleCode, String roleName, String scopeType,
                                      String sourceRoleCode, int permissionCount,
                                      int scopePolicyCount) {
    }
}
