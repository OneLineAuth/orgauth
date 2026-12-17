package com.orgauth.authz.app;

import com.orgauth.authz.infra.RoleAdminMapper;
import com.orgauth.authz.infra.ScopeDimensionAdminMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.DimensionErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.contract.common.PageResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 授权维度注册（{@code orgauth_authz.scope_dimension}）：列表 / 创建 / 停用。
 *
 * <p><b>只给机制，不给语义</b>：本类不内置任何具体口径名，也不预置示例数据。
 * 维度编码与名称一律由租户通过接口登记（I2 不变式：迁移不得写入口径示例）。</p>
 *
 * <p><b>"唯一启用维度不可停用"为什么是硬拒绝</b>：判定侧
 * {@link SessionResolutionService#resolveDimension} 区分 N=0（保留维度 {@code default}）
 * 与 N=1（唯一维度回落）。允许把最后一个启用维度停掉，会让该租户的判定从
 * "唯一维度回落"静默变成"0 维 default 分支"——语义突变，且没有任何一方显式声明过。</p>
 *
 * <p><b>并发</b>：停用前对启用行加 {@code FOR UPDATE}（见
 * {@link ScopeDimensionAdminMapper#selectActiveForUpdate}），两个并发停用不会各自
 * 看到 N=2 后同时落库、把租户变成 0 维。</p>
 */
@Service
public class ScopeDimensionAppService {

    /** 维度编码格式：大写字母开头，后续只允许大写字母、数字、下划线（与判定侧一致）。 */
    static final Pattern DIMENSION_CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]*$");

    /**
     * 保留字：0 维过渡态由判定侧合成 {@code default} 用于响应回显。
     *
     * <p><b>任何租户都不得把 {@code default} 建成业务维度</b>：一旦入库（例如手工写入
     * 一条小写 {@code default} + NULL view 的启用行），判定侧曾按 code 字符串放行的逻辑
     * 就会把它当成"0 维保留维度"，形成一条可被创建的 fail-open 通道。现在解析层只按
     * "启用维度数 = 0" 合成保留维度，本保留字在创建入口直接 400 拒绝。</p>
     */
    static final String RESERVED_DEFAULT_CODE = "default";

    private static final int MAX_DIMENSION_CODE_LENGTH = 64;
    private static final int MAX_DIMENSION_NAME_LENGTH = 200;
    private static final int MAX_PAGE_SIZE = 100;

    private final ScopeDimensionAdminMapper mapper;
    private final RoleAdminMapper roleAdminMapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final AuditTrail auditTrail;

    public ScopeDimensionAppService(ScopeDimensionAdminMapper mapper,
                                    RoleAdminMapper roleAdminMapper,
                                    IdGenerator idGenerator,
                                    ClockProvider clock,
                                    AuditTrail auditTrail) {
        this.mapper = mapper;
        this.roleAdminMapper = roleAdminMapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.auditTrail = auditTrail;
    }

    /**
     * 租户内维度分页列表（含停用项，便于解释"为什么这个维度不可再指定"）。
     *
     * <p>{@code view_code} 取本域视图快照；快照缺行时为 {@code null}，不伪造编码。</p>
     */
    @Transactional(readOnly = true)
    public PageResult<DimensionListItem> list(int page, int size) {
        String tenantId = TenantContext.require();
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        long total = mapper.countDimensions(tenantId);
        List<DimensionListItem> items = mapper.selectDimensionPage(
                        tenantId, (safePage - 1) * safeSize, safeSize)
                .stream()
                .map(row -> new DimensionListItem(
                        str(row, "dimensionCode"),
                        str(row, "dimensionName"),
                        str(row, "viewCode"),
                        bool(row, "isActive")))
                .toList();
        return new PageResult<>(items, total, safePage, safeSize);
    }

    /**
     * 注册维度：编码租户内唯一，默认启用；不自动产生任何授权关系。
     *
     * <p>错误码：{@code view_code} 缺失 → 400 {@code TS-COM-9001}；编码不合正则/超长 →
     * 400 {@code TS-COM-9001}；编码重复（含已停用行占用）→ 409 {@code TS-DIM-1001}；
     * {@code view_code} 不存在或已停用 → 400 {@code TS-COM-9001}。</p>
     *
     * <p>与角色创建不同，这里<b>同事务递增 {@code tenant.policy_version}</b>：启用维度数从
     * 0→1 或 1→2 会改变判定侧的维度解析分支（{@code default} / 唯一回落 / 必须显式指定），
     * 是实际可观察的策略变化，缓存与决策日志必须能感知。</p>
     */
    @Transactional
    public DimensionCreateResult create(String dimensionCode, String dimensionName, String viewCode) {
        String tenantId = TenantContext.require();
        // 保留字先于格式校验：小写 "default" 也应按"保留字"拒绝，而不是落进正则的通用错误。
        rejectReservedDefaultOnCreate(dimensionCode);
        String code = requireDimensionCode(dimensionCode);
        String name = requireDimensionName(dimensionName);
        // 评审 v1.1 #1 / T1 收敛：view_code 必填。
        // 维度没有视图边界时，判定侧无法算出"该维度的可见集合"，只能 fail-closed DENY；
        // 与其让租户建出一个永远判 DENY 的维度，不如在创建时就拒绝（400）。
        // 表结构不动（V23 的 view_id 仍可 NULL）：约束在 API 层，避免再改迁移。
        String requestedViewCode = requireViewCode(viewCode);

        if (mapper.countByCode(tenantId, code) > 0) {
            throw BizException.withData(DimensionErrorCode.DIMENSION_CODE_DUPLICATE,
                    "维度编码已存在：" + code,
                    Map.of("conflict_field", "dimension_code", "existing_code", code));
        }

        String viewId = mapper.selectActiveViewId(tenantId, requestedViewCode);
        if (viewId == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "view_code 不存在或已停用：" + requestedViewCode);
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        String dimensionId = idGenerator.nextId();

        mapper.insertDimension(dimensionId, tenantId, code, name, viewId, actorId, now);
        roleAdminMapper.bumpPolicyVersion(tenantId, actorId, now);

        auditTrail.record("DIMENSION_CREATE", "SCOPE_DIMENSION", dimensionId, null,
                AuditTrail.diff("dimension_code", code, "dimension_name", name,
                        "view_code", requestedViewCode, "is_active", true),
                AuditTrail.diff("dimension_code", code, "dimension_name", name,
                        "view_code", requestedViewCode, "is_active", true));

        return new DimensionCreateResult(code, name, requestedViewCode, true);
    }

    /**
     * 停用维度（{@code is_active = FALSE}，不物理删除）。
     *
     * <p><b>阻断条件</b>：该维度是当前<b>唯一</b>启用维度 → 409 {@code TS-DIM-1002}。
     * 判定依据是"加锁后重新读取的启用集合"，不是停用前的快照，避免并发双停用绕过。</p>
     *
     * <p><b>幂等</b>：已停用维度再次调用直接成功（{@code already_disabled=true}），
     * 不重复写审计，也不重复递增 {@code policy_version}。</p>
     */
    @Transactional
    public DimensionDisableResult disable(String dimensionCode) {
        String tenantId = TenantContext.require();
        String code = requireDimensionCode(dimensionCode);

        Map<String, Object> state = mapper.selectByCode(tenantId, code);
        if (state == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "维度不存在：" + code);
        }
        String dimensionId = str(state, "dimensionId");
        if (!bool(state, "isActive")) {
            return new DimensionDisableResult(code, false, true);
        }

        // 锁住全部启用行后再判定：两个并发停用会在这里串行化，后到者看到的是
        // 前者提交后的真实集合，而不是各自停用前的快照。
        List<Map<String, Object>> active = mapper.selectActiveForUpdate(tenantId);
        boolean targetStillActive = active != null && active.stream()
                .anyMatch(row -> code.equals(str(row, "dimensionCode")));
        if (!targetStillActive) {
            // 并发下已被他人停用：目标状态已达成，按幂等成功返回，不重复写审计。
            return new DimensionDisableResult(code, false, true);
        }
        if (active.size() == 1) {
            throw BizException.withData(DimensionErrorCode.DIMENSION_LAST_ACTIVE,
                    "维度 " + code + " 是当前唯一启用维度，停用后租户会落入 0 维分支；"
                            + "请先启用另一个维度再停用",
                    Map.of("dimension_code", code, "active_dimension_count", 1));
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        int affected = mapper.disableDimension(tenantId, dimensionId, actorId, now);
        if (affected == 0) {
            return new DimensionDisableResult(code, false, true);
        }

        roleAdminMapper.bumpPolicyVersion(tenantId, actorId, now);
        auditTrail.record("DIMENSION_DISABLE", "SCOPE_DIMENSION", dimensionId,
                Map.of("is_active", true), Map.of("is_active", false),
                AuditTrail.diff("dimension_code", code, "is_active", false));
        return new DimensionDisableResult(code, false, false);
    }

    private static String requireDimensionCode(String raw) {
        String code = raw == null ? null : raw.trim();
        if (code == null || code.isEmpty() || code.length() > MAX_DIMENSION_CODE_LENGTH
                || !DIMENSION_CODE_PATTERN.matcher(code).matches()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "dimension_code 必须匹配 " + DIMENSION_CODE_PATTERN.pattern()
                            + " 且长度不超过 " + MAX_DIMENSION_CODE_LENGTH + "：" + raw);
        }
        return code;
    }

    /**
     * 创建入口的保留字拒绝：大小写都拒（"default"/"DEFAULT"/"Default"）。
     *
     * <p>只用于创建，不用于停用——历史环境若已存在保留字行，必须仍能通过停用接口处理，
     * 否则脏数据会永久卡在启用状态。</p>
     */
    private static void rejectReservedDefaultOnCreate(String rawCode) {
        String code = rawCode == null ? null : rawCode.trim();
        if (code != null && RESERVED_DEFAULT_CODE.equalsIgnoreCase(code)) {
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "dimension_code 是保留字，不得作为业务维度创建：default",
                    Map.of("field", "dimension_code",
                            "reserved_word", RESERVED_DEFAULT_CODE));
        }
    }

    private static String requireDimensionName(String raw) {
        String name = raw == null ? null : raw.trim();
        if (name == null || name.isEmpty() || name.length() > MAX_DIMENSION_NAME_LENGTH) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "dimension_name 不能为空且长度不超过 " + MAX_DIMENSION_NAME_LENGTH);
        }
        return name;
    }

    /**
     * {@code view_code} 必填（评审 v1.1 #1 / T1）。
     *
     * <p>缺失 → 400 {@code TS-COM-9001}，{@code data.missing_fields=["view_code"]}，
     * 与同接口其它形状错误保持同一错误码族；存在性与启用状态仍由
     * {@code authz_org_view_snapshot} 校验（维度表对视图是逻辑外键，TD-007 边界）。
     */
    private static String requireViewCode(String raw) {
        String viewCode = raw == null ? null : raw.trim();
        if (viewCode == null || viewCode.isEmpty()) {
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "view_code 必填：维度必须绑定组织视图，否则判定侧无可见集合可算",
                    Map.of("missing_fields", List.of("view_code")));
        }
        return viewCode;
    }

    private static String str(Map<String, Object> row, String key) {
        if (row == null) {
            return null;
        }
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return value == null ? null : String.valueOf(value);
    }

    private static boolean bool(Map<String, Object> row, String key) {
        if (row == null) {
            return false;
        }
        Object value = row.get(key);
        if (value == null) {
            value = row.get(key.toLowerCase());
        }
        return Boolean.TRUE.equals(value) || "t".equals(String.valueOf(value));
    }

    /** 列表元素：只暴露控制台需要的四列，不暴露审计列与内部 ID。 */
    public record DimensionListItem(String dimensionCode, String dimensionName,
                                    String viewCode, boolean isActive) {
    }

    /** 创建结果：回显实际落库的编码/名称/视图与启用状态。 */
    public record DimensionCreateResult(String dimensionCode, String dimensionName,
                                        String viewCode, boolean isActive) {
    }

    /** {@code alreadyDisabled=true} 表示本次调用前维度已停用（幂等命中），未产生新审计。 */
    public record DimensionDisableResult(String dimensionCode, boolean isActive,
                                         boolean alreadyDisabled) {
    }
}
