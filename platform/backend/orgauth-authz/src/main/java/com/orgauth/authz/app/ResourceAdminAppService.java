package com.orgauth.authz.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.ResourceAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.ResourceErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.authz.ResourceReferenceBlockData;
import com.orgauth.contract.common.PageResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 资源 / 动作 / 权限在线注册。
 *
 * <p>E3 之前资源目录只能"写 SQL 预置"：加一个资源要改 V8 种子脚本并重启。本服务把
 * 资源类型、动作清单、{@code resource:action} 权限行放在同一事务里生成，客户 IT
 * 不用碰 SQL。</p>
 *
 * <p><b>动作名存在哪</b>：冻结包不允许改表结构，{@code resource_type.action_list} 仍只存
 * 动作编码数组；动作的中文名写进对应 {@code permission.permission_name}。二者一一对应，
 * 不需要第二张动作表。</p>
 *
 * <p><b>命名校验口径</b>：{@code ^[a-z][a-z0-9_]*$}，资源编码与动作编码都按此收口。
 * 三种写法（{@code order.delete} / {@code ORDER_DELETE} / 中文）一旦放进库，
 * 第三个接入方必然拼错权限码，所以必须在入口拦。</p>
 */
@Service
public class ResourceAdminAppService {

    /**
     * 资源编码与动作编码的唯一合法形态。
     *
     * <p>小写字母开头，后续只允许小写字母、数字、下划线；拼出的权限码为
     * {@code resource_code + ":" + action_code}。</p>
     */
    static final Pattern CODE_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_RESOURCE_CODE_LENGTH = 64;
    /** 64(resource) + 1(:) + 60(action) = 125 < permission_code 的 128。 */
    private static final int MAX_ACTION_CODE_LENGTH = 60;

    private final ResourceAdminMapper mapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;
    private final AuditTrail auditTrail;

    public ResourceAdminAppService(ResourceAdminMapper mapper, IdGenerator idGenerator,
                                   ClockProvider clock, ObjectMapper objectMapper,
                                   AuditTrail auditTrail) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.auditTrail = auditTrail;
    }

    /**
     * 租户内资源类型分页列表（含动作数、权限数、启用状态）。
     *
     * <p>不过滤 {@code is_active}：资源目录页需要看到已停用资源，否则无法解释
     * "为什么这个资源不能再授予"。</p>
     */
    @Transactional(readOnly = true)
    public PageResult<ResourceListItem> list(int page, int size) {
        String tenantId = TenantContext.require();
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        long total = mapper.countResources(tenantId);
        List<ResourceListItem> items = mapper.selectResourcePage(
                        tenantId, (safePage - 1) * safeSize, safeSize)
                .stream()
                .map(row -> new ResourceListItem(
                        str(row, "resourceCode"),
                        str(row, "resourceName"),
                        num(row, "actionCount"),
                        num(row, "permissionCount"),
                        bool(row, "isActive")))
                .toList();
        return new PageResult<>(items, total, safePage, safeSize);
    }

    /**
     * 注册资源并批量生成权限行。
     *
     * <p>编码重复（含已停用资源占用的编码）返回 409 {@code TS-RES-1001}。
     * 唯一约束 {@code uk_resource_type (tenant_id, resource_code)} 是永久约束，
     * 软删不释放编码——否则历史审计里的资源编码会指向另一个含义。</p>
     */
    @Transactional
    public ResourceRegisterResult register(String resourceCode, String resourceName,
                                           List<ActionSpec> actions) {
        String tenantId = TenantContext.require();
        String code = requireCode(resourceCode, "resource_code", MAX_RESOURCE_CODE_LENGTH);
        String name = requireName(resourceName, "resource_name");
        List<ActionSpec> specs = validateActions(actions);

        if (mapper.countResourceByCode(tenantId, code) > 0) {
            throw duplicate("resource_code", code);
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        String resourceTypeId = idGenerator.nextId();
        List<String> codes = specs.stream().map(ActionSpec::code).toList();

        mapper.insertResourceType(resourceTypeId, tenantId, code, name, toJson(codes), actorId, now);
        for (ActionSpec spec : specs) {
            insertPermission(tenantId, resourceTypeId, code, spec, actorId, now);
        }

        auditTrail.record("RESOURCE_REGISTER", "RESOURCE_TYPE", resourceTypeId,
                null, Map.of("resource_code", code, "actions", codes),
                AuditTrail.diff("resource_code", code, "resource_name", name, "actions", codes));
        return new ResourceRegisterResult(code, name, codes, codes.size());
    }

    /**
     * 给已启用资源追加动作，同时生成对应权限。
     *
     * <p>请求内重复、或动作已存在于 {@code action_list}，均按编码重复返回 409。
     * 资源不存在/已停用返回 404。</p>
     */
    @Transactional
    public AppendActionsResult appendActions(String resourceCode, List<ActionSpec> actions) {
        String tenantId = TenantContext.require();
        String code = requireCode(resourceCode, "resource_code", MAX_RESOURCE_CODE_LENGTH);
        Map<String, Object> resource = mapper.selectResourceByCode(tenantId, code);
        if (resource == null || !bool(resource, "isActive")) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "资源不存在或已停用：" + code);
        }
        String resourceTypeId = str(resource, "resourceTypeId");

        List<ActionSpec> specs = validateActions(actions);
        List<String> existing = parseActionList(str(resource, "actionList"));
        for (ActionSpec spec : specs) {
            if (existing.contains(spec.code())) {
                throw duplicate("action_code", spec.code());
            }
            String permissionCode = permissionCode(code, spec.code());
            if (mapper.countPermissionByCode(tenantId, permissionCode) > 0) {
                throw duplicate("permission_code", permissionCode);
            }
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        List<String> merged = new ArrayList<>(existing);
        specs.forEach(spec -> merged.add(spec.code()));
        List<String> appended = specs.stream().map(ActionSpec::code).toList();

        int affected = mapper.updateActionList(tenantId, resourceTypeId, toJson(merged), actorId, now);
        if (affected == 0) {
            // 并发下资源刚被停用：动作没写进去，权限也不能单独生成，否则出现"无主权限"
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "资源已被停用，动作未追加：" + code);
        }
        for (ActionSpec spec : specs) {
            insertPermission(tenantId, resourceTypeId, code, spec, actorId, now);
        }

        auditTrail.record("RESOURCE_ACTION_APPEND", "RESOURCE_TYPE", resourceTypeId,
                Map.of("actions", existing), Map.of("actions", merged),
                AuditTrail.diff("resource_code", code, "appended_actions", appended));
        return new AppendActionsResult(code, appended, merged.size());
    }

    /**
     * 软删资源（{@code is_active = FALSE}）。
     *
     * <p><b>阻断条件</b>：该资源下仍有未闭合的 {@code role_permission}。先回收授权再停用，
     * 避免"资源停了但角色还挂着它的权限"。409 的 {@code data.role_permission_count}
     * 给出引用数。</p>
     *
     * <p><b>幂等</b>：已停用资源再次删除直接成功（{@code already_disabled=true}），
     * 不重复写审计。</p>
     */
    @Transactional
    public ResourceDeleteResult disable(String resourceCode) {
        String tenantId = TenantContext.require();
        String code = requireCode(resourceCode, "resource_code", MAX_RESOURCE_CODE_LENGTH);
        Map<String, Object> resource = mapper.selectResourceByCode(tenantId, code);
        if (resource == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "资源不存在：" + code);
        }
        String resourceTypeId = str(resource, "resourceTypeId");
        if (!bool(resource, "isActive")) {
            return new ResourceDeleteResult(code, false, true);
        }

        int references = mapper.countActiveRolePermissions(tenantId, resourceTypeId);
        if (references > 0) {
            throw BizException.withData(ResourceErrorCode.RESOURCE_IN_USE,
                    "资源 " + code + " 仍被 " + references
                            + " 条生效中的角色权限引用，请先回收后再停用",
                    new ResourceReferenceBlockData(references));
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        int affected = mapper.disableResource(tenantId, resourceTypeId, actorId, now);
        if (affected == 0) {
            // 并发下已被他人停用：目标状态已达成，不重复写审计
            return new ResourceDeleteResult(code, false, true);
        }

        auditTrail.record("RESOURCE_DISABLE", "RESOURCE_TYPE", resourceTypeId,
                Map.of("is_active", true), Map.of("is_active", false),
                AuditTrail.diff("resource_code", code, "is_active", false));
        return new ResourceDeleteResult(code, false, false);
    }

    /**
     * 资源详情（只读）：资源元数据 + 动作清单（动作编码 / 名称 / 权限编码 / 是否启用）。
     *
     * <p>查看不受 {@code is_active} 限制：已停用资源也要能查看，否则无法解释
     * 「这个资源为什么不能再授予」。本方法不提供任何编辑能力。</p>
     */
    @Transactional(readOnly = true)
    public ResourceDetail detail(String resourceCode) {
        String tenantId = TenantContext.require();
        String code = requireCode(resourceCode, "resource_code", MAX_RESOURCE_CODE_LENGTH);
        Map<String, Object> resource = mapper.selectResourceByCode(tenantId, code);
        if (resource == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "资源不存在：" + code);
        }
        List<ResourceActionItem> actions = mapper.selectResourceActions(tenantId, code).stream()
                .map(row -> new ResourceActionItem(
                        str(row, "actionCode"),
                        str(row, "actionName"),
                        str(row, "permissionCode"),
                        bool(row, "enabled")))
                .toList();
        return new ResourceDetail(str(resource, "resourceCode"), str(resource, "resourceName"),
                bool(resource, "isActive"), actions);
    }

    private void insertPermission(String tenantId, String resourceTypeId, String resourceCode,
                                  ActionSpec spec, String actorId, Instant now) {
        mapper.insertPermission(idGenerator.nextId(), tenantId, resourceTypeId,
                permissionCode(resourceCode, spec.code()), spec.name(), actorId, now);
    }

    /** 校验并规范化动作清单：去空格、拒绝空名、拒绝请求内重复。 */
    private List<ActionSpec> validateActions(List<ActionSpec> actions) {
        if (actions == null || actions.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "actions 不能为空");
        }
        Set<String> seen = new LinkedHashSet<>();
        List<ActionSpec> specs = new ArrayList<>(actions.size());
        for (ActionSpec action : actions) {
            if (action == null) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "actions 中不得有空元素");
            }
            String actionCode = requireCode(action.code(), "action_code", MAX_ACTION_CODE_LENGTH);
            String actionName = requireName(action.name(), "action_name");
            if (!seen.add(actionCode)) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "actions 中动作编码重复：" + actionCode);
            }
            specs.add(new ActionSpec(actionCode, actionName));
        }
        return specs;
    }

    private static String permissionCode(String resourceCode, String actionCode) {
        return resourceCode + ":" + actionCode;
    }

    private static String requireCode(String raw, String field, int maxLength) {
        String code = raw == null ? null : raw.trim();
        if (code == null || code.isEmpty() || code.length() > maxLength
                || !CODE_PATTERN.matcher(code).matches()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    field + " 必须匹配 " + CODE_PATTERN.pattern() + " 且长度不超过 "
                            + maxLength + "：" + raw);
        }
        return code;
    }

    private static String requireName(String raw, String field) {
        String name = raw == null ? null : raw.trim();
        if (name == null || name.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, field + " 不能为空");
        }
        return name;
    }

    private static BizException duplicate(String conflictField, String existingCode) {
        return BizException.withData(ResourceErrorCode.RESOURCE_CODE_DUPLICATE,
                conflictField + " 已存在：" + existingCode,
                Map.of("conflict_field", conflictField, "existing_code", existingCode));
    }

    private String toJson(List<String> actionCodes) {
        try {
            return objectMapper.writeValueAsString(actionCodes);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("动作清单序列化失败：" + actionCodes, e);
        }
    }

    /** {@code action_list::text} 解析失败时按空清单处理，避免一条脏数据锁死整个目录。 */
    private List<String> parseActionList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return value == null ? null : String.valueOf(value);
    }

    private static boolean bool(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return Boolean.TRUE.equals(value) || "t".equals(String.valueOf(value));
    }

    private static long num(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** 注册/追加动作的输入单元。 */
    public record ActionSpec(String code, String name) {
    }

    /** 列表元素：动作数取 {@code action_list} 长度，权限数为已生成的 permission 行数。 */
    public record ResourceListItem(String resourceCode, String resourceName,
                                   long actionCount, long permissionCount, boolean isActive) {
    }

    /** 资源详情里的单个动作：权限码固定为 {@code resource_code:action_code}。 */
    public record ResourceActionItem(String actionCode, String actionName,
                                     String permissionCode, boolean enabled) {
    }

    /** 资源详情（只读）。 */
    public record ResourceDetail(String resourceCode, String resourceName, boolean isActive,
                                 List<ResourceActionItem> actions) {
    }

    public record ResourceRegisterResult(String resourceCode, String resourceName,
                                         List<String> actions, int permissionCount) {
    }

    public record AppendActionsResult(String resourceCode, List<String> appendedActions,
                                      int actionCount) {
    }

    /** {@code alreadyDisabled=true} 表示本次调用前资源已停用（幂等命中），未产生新审计。 */
    public record ResourceDeleteResult(String resourceCode, boolean isActive,
                                       boolean alreadyDisabled) {
    }
}
