package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.domain.CollectionDescriptor;
import com.orgauth.authz.domain.CollectionResolution;
import com.orgauth.authz.domain.CollectionResolver;
import com.orgauth.authz.domain.CollectionScope;
import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.AgentDelegationMapper;
import com.orgauth.authz.infra.AgentDelegationRow;
import com.orgauth.authz.infra.DecisionLogEntry;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRow;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import com.orgauth.authz.infra.ExplicitDenyMapper;
import com.orgauth.authz.infra.FieldAccessRuleMapper;
import com.orgauth.authz.infra.FieldAccessRuleRow;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.IsolationUnitRow;
import com.orgauth.authz.infra.ParamConstraintMapper;
import com.orgauth.authz.infra.ParamConstraintRow;
import com.orgauth.authz.infra.PenetrationGrantRow;
import com.orgauth.authz.spi.IsolationGate;
import com.orgauth.authz.spi.PostIsolationGate;
import com.orgauth.authz.spi.SpiCallAudit;
import com.orgauth.authz.spi.SpiCallContext;
import com.orgauth.authz.spi.SpiContributions;
import com.orgauth.authz.spi.SpiContributor;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.AuthErrorCode;
import com.orgauth.common.error.AuthzErrorCode;
import com.orgauth.common.error.ErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 鉴权评估：把"有效授权事实"翻译成 ALLOW/DENY + 行级过滤条件。
 *
 * <p><b>Fail-closed 是第一原则</b>：任何一处无法确定（缺上下文、策略类型不支持、
 * 范围树解析不到），一律 DENY 并在 reason 里写明原因。宁可误拒，不可误放——
 * 误拒是一个工单，误放是一次数据泄露。</p>
 *
 * <p><b>多视图并集</b>：一个角色可能挂多条范围策略（不同视图），这里对 row_filters 做并集，
 * 符合"防漏权"的约定。注意并集的代价是"多给权限"，所以只在 ALLOW 且同一权限内做并集，
 * 不会把不同权限混在一起。</p>
 */
@Service
public class AuthorizationAppService {

    private static final String DECISION_ALLOW = "ALLOW";
    private static final String DECISION_DENY = "DENY";
    /** 审批闸门 / 契约 §5.2：非终局结论，批准后必须重新 /check。 */
    private static final String DECISION_REQUIRE_APPROVAL = "REQUIRE_APPROVAL";
    private static final String DECISION_PATH_FAST = "FAST";
    private static final String DECISION_PATH_TEMPORAL = "TEMPORAL";
    private static final String EXPLICIT_DENY_REASON_PREFIX = "EXPLICIT_DENY: ";
    private static final String ISOLATION_UNRESOLVED_PREFIX = "ISOLATION_UNRESOLVED: ";
    private static final String ISOLATION_CROSS_UNIT_PREFIX = "ISOLATION_CROSS_UNIT: ";
    private static final String ROW_FILTER_OP_UNDER = "UNDER";

    /**
     * Agent 与委托：Agent / 委托相关的 {@code data.reason} 常量（全部走
     * {@code TS-COM-9001 参数不合法}，<b>不新增对外契约码</b>——契约 §0.3 有登记纪律）。
     *
     * <p>与早期版本 的区别：早期版本 用 {@code AGENT_SUBJECT_NOT_SUPPORTED} 一律拒绝；
     * Agent 能力 换成"真解析"，拒绝理由按失败原因细分，调用方才能自助修正。</p>
     */
    static final String MISSING_ON_BEHALF_OF = "MISSING_ON_BEHALF_OF";
    static final String ON_BEHALF_OF_WITHOUT_AGENT_ID = "ON_BEHALF_OF_WITHOUT_AGENT_ID";
    static final String AGENT_SUBJECT_MISMATCH = "AGENT_SUBJECT_MISMATCH";
    static final String AMBIGUOUS_DELEGATION = "AMBIGUOUS_DELEGATION";
    static final String AMBIGUOUS_DELEGATOR_ASSIGNMENT = "AMBIGUOUS_DELEGATOR_ASSIGNMENT";

    /** 穿透审计的动作类型：与普通 ALLOW 的决策日志区分（ADR-015 D5 / R2）。 */
    static final String AUDIT_ACTION_ISOLATION_PENETRATION = "ISOLATION_PENETRATION";

    private final AuthzQueryMapper mapper;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;
    /**
     * ADR-018 §3：默认异步批量写；构造器保留 {@link AuthzDecisionLogMapper} 入参是为了
     * 存量测试与单节点"同步直写"语义。生产由 Spring 注入异步实现。
     */
    private final DecisionLogWriter decisionLogWriter;
    private final ResourceOwnershipMapper ownershipMapper;
    private final ExplicitDenyMapper explicitDenyMapper;
    private final SessionResolutionService sessionResolution;
    private final com.orgauth.common.id.IdGenerator idGenerator;
    private final IsolationMapper isolationMapper;
    private final AuditTrail auditTrail;
    private final CollectionMapper collectionMapper;
    /**
     * v1.3 S3：字段级规则读取入口。为 {@code null} 时视为"没有任何字段规则" →
     * 一律 {@code uncovered=HIDDEN}（最严），而不是全部可见。
     */
    private final FieldAccessRuleMapper fieldAccessRuleMapper;
    /** L2 扩展点（ADR-014）：默认 {@link SpiContributor#disabled()}，判定行为与 v1.2 一致。 */
    private final SpiContributor spiContributor;
    /**
     * Agent 与委托：委托查询。为 {@code null} 表示"本部署没有装配委托能力"，
     * 此时带 {@code agent_id} 的请求一律 DENY（fail-closed），而不是"忽略 agent 按普通人判"。
     */
    private final AgentDelegationMapper agentDelegationMapper;
    /**
     * 参数约束：参数约束查询。为 {@code null} 表示本部署**未装配**参数约束能力；
     * 此时对 {@code tool:*} 动作一律 DENY {@code PARAM_CONSTRAINT_UNSUPPORTED}
     * （fail-closed：不能让"漏装配"变成"约束不生效"）。
     */
    private final ParamConstraintMapper paramConstraintMapper;
    /**
     * 审批闸门：审批闸门。为 {@code null} 表示本部署未启用审批——{@code tool:*} 命中 HIGH 也照常 ALLOW。
     *
     * <p>刻意选择"未装配=不审批"而不是 deny：审批是<b>加严措施</b>，不是安全边界；
     * 安全边界仍是 ALLOW/DENY 与隔离闸门（与 {@link ApprovalGate} 的注释同一口径）。</p>
     */
    private final ApprovalGate approvalGate;
    /**
     * 配额：配额只读查询（契约 §5.4.3）。用于"按动作校验"（§5.4.11）。
     *
     * <p><b>为什么用可选 setter 而不是构造器参数</b>：本类已有 15 个构造器，
     * 每加一个依赖都要同步改 8 处调用点；配额是**只拦不报**的第一阶段，
     * 加构造器参数带来的风险（漏改一处就编译失败、测试夹具全要动）大于收益。
     * 装配不到时退化为"不校验配额"，与 V42 之前的行为一致——而 V42 的表是空的，
     * 现网没有任何 policy，因此这是安全退化。</p>
     */
    private final QuotaService quotaService;

    @Autowired
    public AuthorizationAppService(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper,
                                   AuthzDecisionLogMapper logMapper,
                                   DecisionLogWriter decisionLogWriter,
                                   com.orgauth.common.id.IdGenerator idGenerator,
                                   ResourceOwnershipMapper ownershipMapper,
                                   ExplicitDenyMapper explicitDenyMapper,
                                   SessionResolutionService sessionResolution,
                                   IsolationMapper isolationMapper,
                                   AuditTrail auditTrail,
                                   CollectionMapper collectionMapper,
                                   FieldAccessRuleMapper fieldAccessRuleMapper,
                                   SpiContributor spiContributor,
                                   AgentDelegationMapper agentDelegationMapper,
                                   ParamConstraintMapper paramConstraintMapper,
                                   ApprovalGate approvalGate,
                                   QuotaService quotaService) {
        this.mapper = mapper;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.decisionLogWriter = decisionLogWriter;
        this.ownershipMapper = ownershipMapper;
        this.explicitDenyMapper = explicitDenyMapper;
        this.sessionResolution = sessionResolution;
        this.idGenerator = idGenerator;
        this.isolationMapper = isolationMapper;
        this.auditTrail = auditTrail;
        this.collectionMapper = collectionMapper;
        this.fieldAccessRuleMapper = fieldAccessRuleMapper;
        this.spiContributor = spiContributor == null ? SpiContributor.disabled() : spiContributor;
        this.agentDelegationMapper = agentDelegationMapper;
        this.paramConstraintMapper = paramConstraintMapper;
        this.approvalGate = approvalGate;
        this.quotaService = quotaService;
    }

    /**
     * 批量判定：整批只取一次 {@code now}，两轴与该批所有条目共用同一时刻。
     *
     * <p><b>非法时点参数 → 整批 400（契约 v1.1 §0.7 / T9）</b>：先对全批做时点校验，
     * 任一条只传 {@code as_known_at}（{@code TS-AUTHZ-1003}）或 {@code as_known_at} 晚于
     * now（{@code TS-AUTHZ-1004}）都直接抛出，不做部分成功，也不允许被 catch 成
     * {@code DENY + BATCH_ERROR}。其余业务失败仍保持"单条失败不拖整批"。</p>
     */
    @Transactional
    public CheckDtos.BatchResponse batchCheck(CheckDtos.BatchRequest batch) {
        if (batch == null || batch.requests() == null || batch.requests().isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "requests 不能为空");
        }
        if (batch.requests().size() > 100) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "单批最多 100 条");
        }

        Instant batchNow = clock.now();
        // 先全批校验，避免"前几条已判定/已写日志，后一条非法"的半成功状态。
        // 契约 v2.0 §6-M13：任职/维度缺陷也是"请求缺陷"，必须整批 400，不能吞成单条 DENY。
        List<SessionResolutionService.ResolvedSubject> subjects = new ArrayList<>();
        List<SessionResolutionService.ResolvedDimension> dimensions = new ArrayList<>();
        for (CheckDtos.Request request : batch.requests()) {
            // 契约 v2.0 §6-M9 / §7：body tenant_id 与令牌租户不符是 403 TS-AUTH-1002，
            // 资源归属缺失是 400 TS-AUTHZ-1001；两者都属于整批请求缺陷（§6-M13），
            // 必须在解析/判定之前整批拒绝，不能吞成单条 200 DENY。
            requireBodyTenantMatchesToken(request);
            // Agent 主体：形状校验（400）→ 调用方与 Agent 同单元校验（400）→ 解析 Agent 任职。
            validateAgentSubject(request);
            validateTemporal(request, batchNow);
            // 提前做一次资源归属校验；缺 org_id 时整批 400（doCheck 内仍会再取一次，
            // 但请求缺陷绝不能等到逐条 try/catch 才暴露）。
            Map<String, String> attrs = resolveResourceAttributes(TenantContext.require(), request);
            requireResourceOrgId(attrs);
            String tenantIdForCheck = TenantContext.require();
            Instant batchAsOf = effectiveAsOf(request, batchNow);
            Instant batchAsKnownAt = effectiveAsKnownAt(request, batchNow);
            requireAgentCallerIdentity(tenantIdForCheck, request, batchAsOf, batchAsKnownAt);
            SessionResolutionService.ResolvedSubject subject = resolveCheckSubject(
                    tenantIdForCheck, request, batchAsOf, batchAsKnownAt);
            subjects.add(subject);
            dimensions.add(sessionResolution.resolveDimension(
                    TenantContext.require(), requestedDimension(request)));
        }

        List<CheckDtos.BatchItem> items = new ArrayList<>();
        for (int i = 0; i < batch.requests().size(); i++) {
            CheckDtos.Request request = batch.requests().get(i);
            try {
                items.add(new CheckDtos.BatchItem(i,
                        checkAt(request, batchNow, subjects.get(i), dimensions.get(i)), null));
            } catch (RuntimeException e) {
                // 请求缺陷（任职/维度/时点）已在上面整批 400 抛掉；能走到这里的只有意外异常。
                // 即便如此也不能返回"9 参构造"的半成品：契约 v2.0 §5 要求 200 恒带
                // subject_context + dimension，否则调用方无法区分"无权限"与"问错了维度"。
                items.add(new CheckDtos.BatchItem(i,
                        batchErrorResponse(request, batchNow, subjects.get(i), dimensions.get(i), e),
                        e.getMessage()));
            }
        }
        return new CheckDtos.BatchResponse(items);
    }

    /**
     * 对外入口：先取策略版本号，再评估，最后保证响应一定带上 {@code policy_version} 与
     * {@code decision_path}。
     *
     * <p>为什么不在每个分支里各传一次：DENY 分支有 7 处，逐处传版本号既啰嗦又容易漏。
     * 在这一层统一补齐，任何分支（含未来新增的）都不会漏掉 B8 要求。</p>
     *
     * <p><b>事务标签从 readOnly 改为可写</b>：本方法现在还要写 {@code authz_decision_log}，
     * 而 PostgreSQL 的只读事务会直接拒绝 INSERT。读路径的优化收益远小于丢审计的代价。</p>
     */
    @Transactional
    public CheckDtos.Response check(CheckDtos.Request request) {
        // 契约 v1.1 §0.4 派生 1：一次取 now，两个轴共用同一时刻。
        return checkAt(request, clock.now());
    }

    private CheckDtos.Response checkAt(CheckDtos.Request request, Instant now) {
        String tenantId = TenantContext.require();
        // 契约 v2.0 §6-M9：租户只从令牌解析；body tenant_id 出现且不一致 → 403 TS-AUTH-1002。
        // 必须在解析任职/维度之前拒绝，避免"先按错误租户的请求解析"再报错。
        requireBodyTenantMatchesToken(request);
        // Agent 主体：形状校验（400）→ 调用方与 Agent 同单元校验（400）→ 解析 Agent 任职。
        // 顺序是硬约束：形状缺陷先于查库，同单元校验先于任何判定。
        validateAgentSubject(request);
        // 时点参数先校验：非法时点连"查任职"都不该发生（与 v1.1 的 1003/1004 行为保持一致）。
        validateTemporal(request, now);
        // 契约 v2.0 §2/§3：先解析"以哪个任职、哪个维度判"，解析失败一律 4xx，绝不猜。
        // 解析放在决策日志之前：这些是请求缺陷，不产生判定，也就不写 decision 行。
        Instant asOf = effectiveAsOf(request, now);
        Instant asKnownAt = effectiveAsKnownAt(request, now);
        requireAgentCallerIdentity(tenantId, request, asOf, asKnownAt);
        SessionResolutionService.ResolvedSubject subject =
                resolveCheckSubject(tenantId, request, asOf, asKnownAt);
        SessionResolutionService.ResolvedDimension dimension =
                sessionResolution.resolveDimension(tenantId, requestedDimension(request));
        return checkAt(request, now, subject, dimension);
    }

    /**
     * 本次判定"以谁的任职为准"。
     *
     * <p>普通请求：解析 {@code subject.party_id}（含令牌绑定）。</p>
     *
     * <p><b>Agent 请求：解析 {@code subject.agent_id}</b>——P0 要求"判定一律以 agent_id 为主体"。
     * 此时 {@code party_id} 只是调用方（可能是服务账号），它的单元一致性已由
     * {@link #requireAgentCallerIdentity} 校验，但它<b>不参与</b>授权事实读取：
     * 否则服务账号自己的角色会混进交集，既说不清是"谁的权限"，也会让日志里的
     * {@code party_id} 变成调用方而不是 Agent。</p>
     */
    private SessionResolutionService.ResolvedSubject resolveCheckSubject(String tenantId,
                                                                         CheckDtos.Request request,
                                                                         Instant asOf, Instant asKnownAt) {
        if (isAgentRequest(request)) {
            return sessionResolution.resolveAgentSubject(tenantId, trim(request.subject().agentId()),
                    trim(request.subject().actingAssignmentId()), asOf, asKnownAt);
        }
        return sessionResolution.resolveSubject(tenantId, request, asOf, asKnownAt);
    }

    /** 请求里的维度原值；null 安全（batch 可能传 null 条目，交由解析层统一报 1001）。 */
    private static String requestedDimension(CheckDtos.Request request) {
        return request == null || request.context() == null
                ? null : request.context().dimension();
    }

    private CheckDtos.Response checkAt(CheckDtos.Request request, Instant now,
                                       SessionResolutionService.ResolvedSubject subject,
                                       SessionResolutionService.ResolvedDimension dimension) {
        String tenantId = TenantContext.require();
        long startedAt = System.nanoTime();
        Integer version = mapper.selectPolicyVersion(tenantId);
        String policyVersion = String.valueOf(version);
        // S5 决议 (a)：没有版本历史表，判定所依据的版本与当前最新版本是同一个值；
        // 但语义上要分开回带，并诚实标记 policy_version_exact=false（契约 v1.1 §0.9 TBD-1）。
        String currentPolicyVersion = policyVersion;
        String path = decisionPath(request);
        // 日志必须落"填充后的实际值"（W1-1 决议）：缺省轴与判定内部用的是同一组值。
        Instant asOf = effectiveAsOf(request, now);
        Instant asKnownAt = effectiveAsKnownAt(request, now);

        // ADR-015 隔离判定留痕：由 doCheck 在闸门处填充，供决策日志与穿透审计使用。
        IsolationTrace isolation = new IsolationTrace();
        // ADR-016 集合计数留痕：只记录 id/version/计数，不记录成员 id 列表（D8）。
        CollectionTrace collections = new CollectionTrace();
        // ADR-014 / v1.3-S1：L2 扩展点留痕（实现类、耗时、是否降级、降级原因）→ spi_used。
        SpiTrace spi = new SpiTrace();
        // Agent 与委托：Agent 留痕（委托 ID / 是否降级）。非 Agent 请求全程为空，
        // 决策日志三列保持 NULL —— "没有 Agent"与"Agent 解析失败"必须可区分。
        AgentTrace agentTrace = new AgentTrace();
        CheckDtos.Response response;
        try {
            response = doCheck(request, subject, dimension, now, isolation, collections, spi, agentTrace);
        } catch (RuntimeException e) {
            // 请求缺陷 / 引擎异常都**不产生判定**：decision 列只允许 ALLOW/DENY
            // （ck_adl_decision，VARCHAR(8)）。旧实现写 "ERROR:<异常类名>" 必然违反
            // 列长与约束，异步写入器会把它无限重入队、持续刷 ERROR 日志，甚至拖垮队列。
            // 这里只留 ERROR 日志（带 trace_id 与请求摘要），不再写 decision 行。
            org.slf4j.LoggerFactory.getLogger(AuthorizationAppService.class).error(
                    "判定异常，未写 decision 行（结果按异常返回）tenant={} action={}",
                    tenantId, request == null ? null : request.action(), e);
            throw e;
        }
        // S4：只有"命中 explicit_deny_rule"且"走了 TEMPORAL 路径"两个条件同时成立，
        // 这条 DENY 才需要声明自己不可按历史时点回放。理由前缀是本层识别显式拒绝的唯一
        // 现成信号（doCheck 的所有显式拒绝分支都带该前缀）。
        boolean temporal = DECISION_PATH_TEMPORAL.equals(path);
        boolean explicitDenyHit = response.reason() != null
                && response.reason().startsWith(EXPLICIT_DENY_REASON_PREFIX);
        boolean denyNotTimeAware = explicitDenyHit && temporal;
        // S7：TEMPORAL 的 UNDER 来自"判定当时"的组织路径，当前快照可能已经不同，
        // 因此标记为不可展开；FAST 的 UNDER 用当前快照展开是对的。
        boolean hasUnder = response.rowFilters() != null
                && response.rowFilters().stream()
                        .anyMatch(filter -> ROW_FILTER_OP_UNDER.equals(filter.op()));
        boolean rowFilterExpandable = !(temporal && hasUnder);
        // 契约 v2.0 §5：200 的 DENY 也必须带 subject_context + dimension，
        // 否则调用方无法区分"无权限"与"问错了任职/维度"。在出口统一补齐，任何分支都不会漏。
        // 同时补齐 §5 的"恒有"字段 as_of / as_known_at（填充后的实际值，不是请求原文），
        // 以及 ALLOW 必填的 scope_policy_hash（由 doCheck 在解释授权事实时算出）。
        // 参数约束（契约 §5.1）：param_constraints 只在 Agent 场景出现；Agent 的 DENY 也回 []
        // （不回显不可满足的原始约束），普通请求保持 null —— @JsonInclude(NON_NULL) 保证键不出现。
        List<CheckDtos.ParamConstraint> paramConstraintsForWire = isAgentRequest(request)
                ? (response.paramConstraints() == null ? List.of() : response.paramConstraints())
                : null;
        // 配额（契约 §5.4.4）：quota 只在 Agent 分支出现；普通请求保持 null → 键不出现。
        // 校验按动作走（§5.4.11）：普通请求超限时这里仍是 null，但 decision 已是 DENY + QUOTA_EXCEEDED。
        CheckDtos.Response.Quota quotaForWireX = null;
        if (isAgentRequest(request) && agentTrace != null && agentTrace.quotaInfo != null) {
            QuotaService.Info qi = agentTrace.quotaInfo;
            quotaForWireX = new CheckDtos.Response.Quota(qi.remaining(), qi.wouldExceed(), qi.limit(),
                    qi.windowKind(), qi.windowEnd());
        }
        response = new CheckDtos.Response(
                response.decision(), response.rowFilters(), response.reason(), policyVersion,
                false, currentPolicyVersion, path, denyNotTimeAware, rowFilterExpandable,
                // Agent 与委托：Agent 分支会自带 subject_context（含 degraded）；普通分支仍由出口
                // 用本次会话任职重建 —— 两条路径的字段来源不同，但对外形状完全相同。
                response.subjectContext() != null
                        ? response.subjectContext()
                        : new CheckDtos.SubjectContext(subject.assignmentId(), subject.legalEntityId(),
                                subject.orgUnitId(), subject.positionId()),
                dimension.code(), response.scopePolicyHash(), asOf, asKnownAt,
                // Agent 分支的集合计数可能来自"委托人那一侧"的可见单元；普通分支沿用汇总 trace。
                response.collectionScope() != null ? response.collectionScope() : collections.toScope(),
                // v1.3 S3：字段策略随出口统一透传；DENY 分支没有做字段合成，
                // 其默认值就是最严全集（fields=[] / uncovered=HIDDEN）。
                response.fieldPolicy(),
                // ADR-019 D10：授予来源是增量字段；DENY / 无来源时为 null。
                response.grantSources(),
                // 参数约束：仅 Agent 场景非 null（普通请求 null → 键不出现）。
                paramConstraintsForWire,
                // 审批闸门：仅 REQUIRE_APPROVAL 非 null（其余场景 null → 键不出现）。
                response.approvalTicketId(), response.approvalExpiresAt(),
                // 配额：仅 Agent 且有生效配额时非 null（普通请求 null → 键不出现）。
                quotaForWireX);
        // ADR-015 D5 / R2：穿透放行必须与普通 ALLOW 区分——普通 ALLOW 只落决策日志，
        // 穿透 ALLOW 额外在 audit_log 单列一行 ISOLATION_PENETRATION（同事务，失败即回滚）。
        if (DECISION_ALLOW.equals(response.decision()) && isolation.penetrationGrantId != null) {
            recordPenetrationAudit(request, subject, isolation);
        }
        recordDecision(tenantId, request, subject, response.decision(), response, version, startedAt,
                now, path, asOf, asKnownAt, isolation, collections, spi, agentTrace);
        return response;
    }

    /**
     * 批量条目的意外失败项：仍补齐 §5 的举证字段（subject_context / dimension / 两轴时点）。
     *
     * <p>不入 decision 日志：这些条目没有产生判定（{@code /check} 单条入口在异常时
     * 会写 {@code ERROR:} 行，批量入口由 {@link #batchCheck} 整体失败留痕）。
     */
    private static CheckDtos.Response batchErrorResponse(CheckDtos.Request request, Instant now,
                                                         SessionResolutionService.ResolvedSubject subject,
                                                         SessionResolutionService.ResolvedDimension dimension,
                                                         RuntimeException e) {
        return new CheckDtos.Response("DENY", List.of(), "BATCH_ERROR: " + e.getMessage(),
                null, false, null, decisionPath(request), false, true,
                new CheckDtos.SubjectContext(subject.assignmentId(), subject.legalEntityId(),
                        subject.orgUnitId(), subject.positionId()),
                dimension.code(), null,
                effectiveAsOf(request, now), effectiveAsKnownAt(request, now));
    }

    /**
     * 写决策日志。
     *
     * <p><b>写日志失败绝不改变判定结果</b>：鉴权的可用性优先于审计的完整性。
     * 但失败必须留 ERROR 日志并带上完整请求——否则"审计缺了一段"会无人知晓。
     * 这个取舍是有代价的（可能丢日志），所以监控侧应对 ERROR 关键字告警。</p>
     */
    private void recordDecision(String tenantId, CheckDtos.Request request,
                                SessionResolutionService.ResolvedSubject subject,
                                String decision, CheckDtos.Response response, Integer policyVersion,
                                long startedAt, Instant decisionAt, String decisionPath,
                                Instant asOf, Instant asKnownAt, IsolationTrace isolation,
                                CollectionTrace collections, SpiTrace spi, AgentTrace agentTrace) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (request != null) {
                payload.put("action", request.action());
                // 新旧身份字段都原样留档：过渡期要能回答"调用方到底传的是 subject 还是 principal"。
                payload.put("subject", request.subject());
                payload.put("principal", request.principal());
                payload.put("resource", request.resource());
                payload.put("context", request.context());
            }
            if (response != null) {
                payload.put("reason", response.reason());
                payload.put("row_filters", response.rowFilters());
                // 举证字段进 JSON：日志要能独立回答"以哪个任职、哪个维度判的"（验收 C）。
                payload.put("subject_context", response.subjectContext());
                payload.put("dimension", response.dimension());
                // ADR-019 D10：来源与岗位必须可解释（V35 两列 + JSON 双写）。
                payload.put("grant_sources", response.grantSources());
                payload.put("position_id", response.subjectContext() == null
                        ? null : response.subjectContext().positionId());
                // Agent 与委托：Agent 三要素进 JSON（与 V38 的三列双写），
                // 让"审计只读日志"也能回答"是哪个 Agent、代表谁、凭哪条委托"。
                if (agentTrace != null && agentTrace.agentId != null) {
                    payload.put("agent_id", agentTrace.agentId);
                    payload.put("on_behalf_of", agentTrace.onBehalfOf);
                    payload.put("delegation_id", agentTrace.delegationId);
                    payload.put("isolation_degraded", agentTrace.degraded);
                    // 参数约束 / 契约 §5.1：DENY 时响应只回 []，日志必须留下两侧原始约束
                    // 与失败原因——否则"拒了"这件事在审计里说不清。
                    payload.put("param_constraints", response.paramConstraints());
                    payload.put("param_constraints_agent", agentTrace.agentParamConstraints);
                    payload.put("param_constraints_delegator", agentTrace.delegatorParamConstraints);
                    payload.put("param_constraints_result", agentTrace.paramConstraintsResult);
                    if (agentTrace.paramConstraintsFailedParam != null) {
                        Map<String, Object> conflict = new LinkedHashMap<>();
                        conflict.put("param", agentTrace.paramConstraintsFailedParam);
                        conflict.put("detail", agentTrace.paramConstraintsDetail);
                        payload.put("param_constraints_conflict", conflict);
                    }
                }
                // 配额 / 契约 §5.4.10：多窗口命中属于配置错误——照旧执行，但必须留痕，
                // 否则客户以为月配额在生效、实际只受日配额约束，日志里还看不出来。
                if (agentTrace != null && agentTrace.quotaWindowSelected != null) {
                    payload.put("quota_window_selected", agentTrace.quotaWindowSelected);
                    payload.put("quota_window_ambiguous", agentTrace.quotaWindowAmbiguous);
                    // v2.12：这条规则是从四级里的哪一级命中的（payload-only，不是对外契约）。
                    if (agentTrace.quotaRuleLevel > 0) {
                        payload.put("quota_rule_level", agentTrace.quotaRuleLevel);
                    }
                }
                // 审批闸门 / 契约 §5.2：审批证据进 payload（列另有 approval_ticket_id）。
                // 普通请求也可能命中高风险工具，所以这段不挂在 agent 分支下。
                if (response.approvalTicketId() != null) {
                    payload.put("approval_ticket_id", response.approvalTicketId());
                    payload.put("approval_expires_at", response.approvalExpiresAt());
                    payload.put("risk_level", agentTrace == null ? null : agentTrace.approvalRiskLevel);
                }
                // v1.3 S3：字段策略必须可解释——审计要能回答"这次为什么给/不给某个字段"。
                payload.put("field_policy", response.fieldPolicy());
                // ADR-016 R1：集合过滤必须在日志里可解释；这里只放计数与 id/version，不放成员 id 列表。
                if (response.collectionScope() != null) {
                    payload.put("collection_scope", response.collectionScope());
                }
            }
            // 评审 v1.1 #3：令牌为服务级 API Key（无 party）时允许调用方声明 subject，
            // 但审计必须能回答"是哪个客户端替谁发起的判定"——所以 client_id 同时写进
            // 列（authz_decision_log.client_id）和 payload，避免统计口径只落在列上、排障时看不到。
            payload.put("client_id", CallerContext.current());
            String json = objectMapper.writeValueAsString(payload);
            int latencyMs = (int) ((System.nanoTime() - startedAt) / 1_000_000L);
            String partyId = subject != null ? subject.partyId() : partyIdOf(request);
            String traceId = org.slf4j.MDC.get("trace_id");

            // V25：两单元列恒写（解析不到时自然为 null）；穿透授权 ID 只写"实际放行"的判定，
            // 避免把"命中穿透但仍被显式拒绝"记成一次穿透放行。
            String subjectIsolationUnitId = isolation == null ? null : isolation.subjectUnitId;
            String resourceIsolationUnitId = isolation == null ? null : isolation.resourceUnitId;
            String penetrationGrantId = isolation != null && DECISION_ALLOW.equals(decision)
                    ? isolation.penetrationGrantId : null;
            // ADR-016 R1/D3：集合只记 id + version + 过滤计数（不写成员 id 列表）。
            // 多集合在列上只能承载一个"主集合"，完整逐集合计数已在 payload.collection_scope。
            String collectionId = collections == null ? null : collections.primaryId;
            Integer collectionVersion = collections == null || collections.primaryVersion <= 0
                    ? null : collections.primaryVersion;
            Integer filteredOutCount = collections == null || collections.primaryId == null
                    ? null : collections.totalFiltered;
            // ADR-014 / v1.3-S1：spi_used 只记事实（spi / impl / ms / degraded / reason），
            // 不记决定。未参与任何扩展点时为 NULL，而不是空数组——"没有参与"和"参与了但没产出"
            // 必须可区分。序列化失败绝不能影响判定：它被包在同一个 try 里，失败只丢日志。
            java.util.List<SpiCallAudit> spiAudits = spi == null
                    ? java.util.List.of() : spi.audits();
            String spiUsedJson = spiAudits.isEmpty() ? null
                    : objectMapper.writeValueAsString(spiAudits);
            // ADR-018 §3：把"判定当时的事实"冻结成条目，交给异步批量写入器。
            // 请求线程不再等 INSERT；队列满时 writer 会自动降级为独立事务同步写。
            DecisionLogEntry entry = new DecisionLogEntry();
            entry.setLogId(idGenerator.nextId());
            entry.setTenantId(tenantId);
            entry.setPartyId(partyId);
            entry.setPayload(json);
            entry.setDecision(decision);
            entry.setLatencyMs(latencyMs);
            entry.setPolicyVersion(policyVersion == null ? 0L : policyVersion.longValue());
            entry.setTraceId(traceId);
            entry.setActorId(partyId == null ? "ANONYMOUS" : partyId);
            entry.setNow(decisionAt);
            entry.setClientId(CallerContext.current());
            entry.setDecisionPath(decisionPath);
            entry.setAsOf(asOf);
            entry.setAsKnownAt(asKnownAt);
            entry.setActionCode(request == null ? null : request.action());
            entry.setSubjectIsolationUnitId(subjectIsolationUnitId);
            entry.setResourceIsolationUnitId(resourceIsolationUnitId);
            entry.setPenetrationGrantId(penetrationGrantId);
            entry.setCollectionId(collectionId);
            entry.setCollectionVersion(collectionVersion);
            entry.setFilteredOutCount(filteredOutCount);
            entry.setSpiUsed(spiUsedJson);
            // ADR-019 / V35：会话任职的岗位与命中来源（可空；来源为空时写 NULL 而不是空数组）。
            entry.setPositionId(subject == null ? null : subject.positionId());
            java.util.List<String> sources = response == null ? null : response.grantSources();
            entry.setGrantSources(sources == null || sources.isEmpty() ? null
                    : objectMapper.writeValueAsString(sources));
            // Agent 与委托 / V38：Agent 三列只在 Agent 场景写值，普通请求保持 NULL。
            entry.setAgentId(agentTrace == null ? null : agentTrace.agentId);
            entry.setOnBehalfOf(agentTrace == null ? null : agentTrace.onBehalfOf);
            entry.setDelegationId(agentTrace == null ? null : agentTrace.delegationId);
            // 审批闸门 / V40：审批工单单列（仅 REQUIRE_APPROVAL 非空）。
            entry.setApprovalTicketId(response == null ? null : response.approvalTicketId());
            decisionLogWriter.write(entry);
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(AuthorizationAppService.class)
                    .error("鉴权决策日志写入失败（判定结果不受影响）action={} tenant={}",
                            request == null ? null : request.action(), tenantId, e);
        }
    }

    /**
     * ADR-015 D5 / R2：穿透放行的独立审计事件。
     *
     * <p>不复用 {@code AUTHZ_CHECK}：按 {@code action_type='ISOLATION_PENETRATION'}
     * 就能把穿透从普通放行里筛出来。{@code operator_id} 必须是主体 party 而不是
     * 令牌主体（服务级 API Key 场景下两者不同），因此走 {@link AuditTrail#recordAs}。</p>
     */
    private void recordPenetrationAudit(CheckDtos.Request request,
                                        SessionResolutionService.ResolvedSubject subject,
                                        IsolationTrace isolation) {
        Map<String, Object> resource = new LinkedHashMap<>();
        if (request != null && request.resource() != null) {
            resource.put("type", request.resource().type());
            resource.put("id", request.resource().id());
            resource.put("org_id", request.resource().contextAttributes() == null
                    ? null : request.resource().contextAttributes().get("org_id"));
        }
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("from_unit", isolation.subjectUnitId);
        diff.put("to_unit", isolation.resourceUnitId);
        diff.put("grant_id", isolation.penetrationGrantId);
        // R2：审计必须能回答"以什么理由、谁批准的"，理由与批准人不得只留在授权表里。
        diff.put("reason", isolation.penetrationReason);
        diff.put("approved_by", isolation.penetrationApprovedBy);
        diff.put("resource", resource);
        diff.put("action", request == null ? null : request.action());
        auditTrail.recordAs(subject.partyId(), AUDIT_ACTION_ISOLATION_PENETRATION,
                "ISOLATION_UNIT", isolation.resourceUnitId, null, null, diff);
    }

    /** 决策日志 party_id：优先已解析的会话主体，其次 v1 过渡字段。 */
    private static String partyIdOf(CheckDtos.Request request) {
        if (request == null) {
            return null;
        }
        if (request.subject() != null && request.subject().partyId() != null) {
            return request.subject().partyId();
        }
        return request.principal() == null ? null : request.principal().partyId();
    }

    /**
     * ADR-019 D7：按"本轮实际参与判定的行"归因来源。
     *
     * <p>只统计过完维度边界与时间窗之后的行——否则会出现"岗位授权在另一维度，
     * 却被记成来源 POSITION"的假解释。role_assignment_id 在两源之间唯一，可据此归因。</p>
     */
    private static Set<String> resolveGrantSources(List<AuthzGrantRow> effectiveGrants,
                                                   List<AuthzGrantRow> assignmentGrants,
                                                   List<AuthzGrantRow> positionGrants) {
        Set<String> positionIds = new java.util.HashSet<>();
        for (AuthzGrantRow grant : positionGrants) {
            if (grant != null && grant.getRoleAssignmentId() != null) {
                positionIds.add(grant.getRoleAssignmentId());
            }
        }
        Set<String> assignmentIds = new java.util.HashSet<>();
        for (AuthzGrantRow grant : assignmentGrants) {
            if (grant != null && grant.getRoleAssignmentId() != null) {
                assignmentIds.add(grant.getRoleAssignmentId());
            }
        }
        Set<String> sources = new TreeSet<>();
        for (AuthzGrantRow grant : effectiveGrants) {
            String id = grant == null ? null : grant.getRoleAssignmentId();
            if (id != null && positionIds.contains(id)) {
                sources.add("POSITION");
            } else if (id != null && assignmentIds.contains(id)) {
                sources.add("ASSIGNMENT");
            }
        }
        return sources;
    }

    /** 岗位来源才追加后缀；ASSIGNMENT-only 的 reason 与 v1.5 逐字一致。 */
    private static String sourceSuffix(Set<String> grantSources) {
        return grantSources != null && grantSources.contains("POSITION")
                ? ";Sources:" + String.join(",", grantSources)
                : "";
    }

    private CheckDtos.Response doCheck(CheckDtos.Request request,
                                       SessionResolutionService.ResolvedSubject subject,
                                       SessionResolutionService.ResolvedDimension dimension,
                                       Instant now,
                                       IsolationTrace isolation,
                                       CollectionTrace collections,
                                       SpiTrace spi,
                                       AgentTrace agentTrace) {
        String tenantId = TenantContext.require();

        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "action 不能为空（形如 order:delete）");
        }

        // 契约 v1.1 §0.4：四种组合照真值表实现。now 由调用方一次取好传进来，这里不再取时间。
        // 都不传 → 两轴同 now；只传 as_of → as_known_at=now；只传 as_known_at → 1003。
        validateTemporal(request, now);
        Instant asOf = effectiveAsOf(request, now);
        Instant asKnownAt = effectiveAsKnownAt(request, now);

        Map<String, String> attrs = resolveResourceAttributes(tenantId, request);
        requireResourceOrgId(attrs);

        // Agent 与委托：Agent 请求走独立分支。
        // 为什么不是"在主链路里插 if"：本轮红线是"交集"，它与普通请求的
        // "单源合成 + 并集"是两种不同的合成规则。混在同一条 for 循环里，
        // 任何一次后续改动都可能让普通请求被动获得交集语义（或反之）。
        // 普通分支的代码因此保持逐字未改。
        if (isAgentRequest(request)) {
            return doCheckAsAgent(request, subject, dimension, now, attrs, isolation, collections, spi,
                    agentTrace);
        }

        // ------------------------------------------------------------------
        // ADR-015 D4 隔离闸门（★ 位置是硬约束）：
        //   必须在 requireResourceOrgId 之后、explicitDenyMapper.match 与
        //   selectGrantsByAssignment 之前。跨单元且无穿透 → 就地 DENY，
        //   本请求不产生任何授权表读取（G6 用 mapper 调用断言证明）。
        //   两次点查只读本 schema 快照，不递归组织树、不跨 schema 回源。
        // ------------------------------------------------------------------
        String resourceType = request.resource() == null ? null : request.resource().type();
        IsolationUnitRow subjectUnit = isolationMapper.selectCurrentIsolationUnit(
                tenantId, subject.orgUnitId());
        IsolationUnitRow resourceUnit = isolationMapper.selectCurrentIsolationUnit(
                tenantId, attrs.get("org_id"));
        isolation.subjectUnitId = subjectUnit == null ? null : subjectUnit.getIsolationUnitId();
        isolation.resourceUnitId = resourceUnit == null ? null : resourceUnit.getIsolationUnitId();

        // D7：主体或资源任一解析不到 → 200 DENY（不新增 4xx、不回落租户）。
        // R3：只用 ISOLATION_UNRESOLVED 这一种措辞，不细分为"主体无归属/资源无归属"。
        if (subjectUnit == null || resourceUnit == null) {
            return CheckDtos.Response.deny(ISOLATION_UNRESOLVED_PREFIX
                    + "主体或资源的隔离单元无法解析（subject.org_unit_id=" + nz(subject.orgUnitId())
                    + ", resource.org_id=" + attrs.get("org_id")
                    + "）；不跳过闸门、不回落租户（Fail-closed）");
        }

        if (!subjectUnit.getIsolationUnitId().equals(resourceUnit.getIsolationUnitId())) {
            // D5：跨单元必须命中显式穿透授权。层级向上包含不产生穿透；
            // 判定侧只消费 target_path 的向下包含（resourcePath <@ target_path）。
            PenetrationGrantRow penetration = isolationMapper.selectPenetrationGrant(
                    tenantId, subject.partyId(), resourceUnit.getIsolationPath(), resourceType, now);
            if (penetration == null) {
                // D7：跨单元且无穿透 → 200 DENY，reason 前缀固定为 ISOLATION_CROSS_UNIT。
                return CheckDtos.Response.deny(ISOLATION_CROSS_UNIT_PREFIX
                        + "主体单元 " + subjectUnit.getIsolationUnitId()
                        + " 与资源单元 " + resourceUnit.getIsolationUnitId()
                        + " 不同，且无有效穿透授权");
            }
            isolation.penetrationGrantId = penetration.getGrantId();
            isolation.penetrationReason = penetration.getReason();
            isolation.penetrationApprovedBy = penetration.getApprovedBy();
        }

        // ------------------------------------------------------------------
        // ADR-014 / v1.3-S1 · L2 扩展点（SPI）调用点。位置是硬约束：必须在 ADR-015
        // 隔离闸门之后（I5「隔离 ≠ 维度，SPI 产生的范围仍须过闸门」）。
        //
        // 顺序不是靠这条注释保证的：IsolationGate.evaluate(...) 是唯一的令牌工厂，
        // PostIsolationGate.spi(...) 是唯一的调用入口；没有闸门放行就拿不到令牌，
        // 拿到令牌而闸门未放行则直接抛 IllegalStateException。行为测试另证：
        // 隔离 DENY 路径上 SPI 实现一次都不会被调用。
        //
        // 收紧语义（I4）：身份/范围降级或为空 → 就地 DENY，绝不"跳过 SPI 继续用内核逻辑"。
        // ------------------------------------------------------------------
        PostIsolationGate postIsolation = IsolationGate.evaluate(
                isolation.subjectUnitId, isolation.resourceUnitId, isolation.penetrationGrantId);
        SpiCallContext spiContext = spiCallContext(tenantId, subject, dimension, request, attrs,
                asOf, asKnownAt);
        SpiContributions spiContributions = postIsolation.spi(spiContributor, spiContext);
        spi.set(spiContributions);
        if (spiContributions.subject().denies()) {
            return CheckDtos.Response.deny("SPI_SUBJECT_DEGRADED: " + spiContributions.subject().reason()
                    + "（扩展点不可用一律收紧，不回落内置身份解析）");
        }
        if (spiContributions.scope().denies()) {
            return CheckDtos.Response.deny("SPI_SCOPE_"
                    + (spiContributions.scope().degraded() ? "DEGRADED" : "EMPTY")
                    + ": " + spiContributions.scope().reason()
                    + "（扩展点失败/空集一律按空集收紧）");
        }

        String explicitDenyReason = explicitDenyMapper.match(
                tenantId, subject.partyId(), request.action(),
                resourceType, attrs.get("org_id"));
        if (explicitDenyReason != null) {
            return CheckDtos.Response.deny(EXPLICIT_DENY_REASON_PREFIX + explicitDenyReason);
        }

        // 契约 v2.0 §4-S3 / 评审 v1.1 #1：无边界即拒绝（fail-closed），且在查 grants 之前返回。
        // 只对"已配置的业务维度"生效：其 view_id 为空 → 该维度没有可判定的"可见集合"，
        // 绝不能把"没有边界"当成"全视图生效"（跨维取宽）。0 维合成的保留维度不参与授权，
        // 不在此列，也绝不按 code == "default" 字符串识别例外。
        if (dimension != null && !dimension.reservedDefault()
                && (dimension.viewId() == null || dimension.viewId().isBlank())) {
            return CheckDtos.Response.deny(
                    "DIMENSION_NOT_APPLICABLE: 维度 " + dimension.code()
                            + " 未绑定组织视图（scope_dimension.view_id 为空），"
                            + "无法确定该维度的可见集合（Fail-closed）");
        }

        // 契约 v2.0 §4-S1：只读 subject_context.assignment_id 这一条任职的授权。
        // 不能用按 party 的 selectGrants——那等价于多任职并集，是 v2 明令取消的语义。
        // ADR-019 D2（7a）：ASSIGNMENT 源原 SQL 逐字不动。
        List<AuthzGrantRow> assignmentGrants = mapper.selectGrantsByAssignment(
                tenantId, subject.partyId(), subject.assignmentId(),
                request.action(), asOf, asKnownAt);
        List<AuthzGrantRow> grants = new ArrayList<>(assignmentGrants);
        // ADR-019 D2（7b）：岗位源由会话任职的 position_id 触发；为空不发起查询
        // （存量 17 条成本为 0，行为与 v1.5 完全一致）。岗位只能由本人有效任职推出，
        // 请求里的 position_id / context_attributes.position_id 一律忽略、不参与判定。
        List<AuthzGrantRow> positionGrants = List.of();
        if (subject.positionId() != null && !subject.positionId().isBlank()) {
            positionGrants = mapper.selectPositionGrantsByAssignment(
                    tenantId, subject.partyId(), subject.assignmentId(), subject.positionId(),
                    request.action(), asOf, asKnownAt);
            grants.addAll(positionGrants);
        }
        // 契约 v2.0 §4-S2/S3：本次判定只属于已解析的维度。scope_policy.view_id 是维度边界，
        // 非空且不等于声明维度的 view_id 的行一律不参与本次计算——不允许"别的维度也 ALLOW，
        // 就顺手取并/取宽"。
        // ADR-019 D2（7c）：先并后收窄。逐行谓词可交换，但空集判定不可交换；
        // 若两个来源各自判空集，"只有岗位授权"的人会被误判成 NO_GRANT_IN_DIMENSION。
        List<AuthzGrantRow> dimensionGrants = restrictToDimension(grants, dimension);
        // v1.3 S2：只对**本维度可能参与判定**的授权关系按 as_of 实时求值时间窗。
        // 未命中/求值失败只剔除这一条（不贡献权限），不是整单 DENY；
        // 没有 time_window 的行原样保留（v1.2 行为不变），也不产生额外 SPI 调用。
        // ADR-019 D2（7d）：时间窗对两源一视同仁。
        dimensionGrants = applyTimeWindows(postIsolation, spiContributor, spiContext, spi,
                dimensionGrants);
        // ADR-019 D7：记录"本轮命中的授权来源"，回收/审计要能回答来源。
        Set<String> grantSources = resolveGrantSources(dimensionGrants, assignmentGrants, positionGrants);
        // ADR-019 D2（7e）：并集为空才 DENY。措辞与 v1.5 完全一致（不新增 reason 前缀）。
        if (dimensionGrants.isEmpty()) {
            return CheckDtos.Response.deny(
                    "NO_GRANT_IN_DIMENSION: 该任职 " + subject.assignmentId() + " 在维度 "
                            + dimension.code() + " / 此时点对 " + request.action() + " 无授权");
        }

        Map<String, CheckDtos.RowFilter> filters = new LinkedHashMap<>();
        Set<String> roles = new TreeSet<>();

        for (AuthzGrantRow grant : dimensionGrants) {
            String ruleType = grant.getScopeRuleType();
            if (ruleType == null) {
                // 有权限但没有范围策略：GLOBAL 角色视为不限制，其余一律 fail-closed
                if ("GLOBAL".equals(grant.getScopeType())) {
                    filters.putIfAbsent("ALL", CheckDtos.RowFilter.all());
                    roles.add(grant.getRoleCode());
                    continue;
                }
                return CheckDtos.Response.deny(
                        "NO_SCOPE_POLICY: 角色 " + grant.getRoleCode() + " 有空范围策略，拒绝放行");
            }

            switch (ruleType) {
                case "ALL" -> filters.putIfAbsent("ALL", CheckDtos.RowFilter.all());
                case "SELF" -> {
                    String owner = attrs.get("owner_party_id");
                    if (owner == null || owner.isBlank()) {
                        return CheckDtos.Response.deny(
                                "SELF_ATTR_MISSING: 策略要求 owner_party_id，但调用方未提供（Fail-closed）");
                    }
                    filters.putIfAbsent("SELF", CheckDtos.RowFilter.eq("owner_party_id", owner));
                }
                case "ORG_TREE" -> {
                    String orgUnitId = extractOrgUnitId(grant.getScopeRuleValue());
                    if (orgUnitId == null) {
                        return CheckDtos.Response.deny("POLICY_MALFORMED: ORG_TREE 策略缺少 org_unit_id");
                    }
                    // 评审 v1.1 #2：策略未绑视图就是"策略残缺"，不得用 dimension.viewId() 顶替。
                    // 顶替会把"策略没声明视图"改写成"策略绑定到维度视图"，结论由 DENY 变 ALLOW——收宽。
                    String viewId = grant.getViewId();
                    if (viewId == null || viewId.isBlank()) {
                        return CheckDtos.Response.deny(
                                "POLICY_MALFORMED: ORG_TREE 策略缺少 view_id（不得以维度视图隐式顶替）");
                    }
                    // 双轴分开传：valid 轴用 asOf（那一刻组织挂在哪），transaction 轴用 asKnownAt（当时知道哪版）。
                    // 只传 asKnownAt 的做法会让历史回放拿今天的路径展开子树，S3 决议的第 1 处缺陷就是它。
                    String path = mapper.selectOrgPath(tenantId, viewId, orgUnitId, asOf, asKnownAt);
                    if (path == null) {
                        return CheckDtos.Response.deny(
                                "ORG_TREE_UNRESOLVED: 策略指向的组织在视图 " + viewId + " 下不存在");
                    }
                    filters.putIfAbsent("UNDER:" + path, CheckDtos.RowFilter.under(path));
                }
                case "COLLECTION" -> {
                    String collectionId = extractCollectionId(grant.getScopeRuleValue());
                    if (collectionId == null) {
                        return CheckDtos.Response.deny(
                                "POLICY_MALFORMED: COLLECTION 策略缺少 collection_id");
                    }
                    // D5：集合不自带维度，策略必须已经绑定视图；空视图不是"全部视图"。
                    String collectionViewId = grant.getViewId();
                    if (collectionViewId == null || collectionViewId.isBlank()) {
                        return CheckDtos.Response.deny(
                                "POLICY_MALFORMED: COLLECTION 策略缺少 view_id（不得以维度视图隐式顶替）");
                    }
                    CheckDtos.Response denied = resolveCollection(tenantId, collectionId, collectionViewId,
                            asOf, asKnownAt, isolation, collections, filters);
                    if (denied != null) {
                        return denied;
                    }
                }
                default -> {
                    // CUSTOM_EXPRESSION（SpEL）尚未实现：宁可拒绝，也不跳过策略当作放行
                    return CheckDtos.Response.deny(
                            "POLICY_UNSUPPORTED: 策略类型 " + ruleType + " 尚未实现（Fail-closed）");
                }
            }
            roles.add(grant.getRoleCode());
        }

        // ADR-015 D8：租户存在多个隔离单元时，裸 ALL 会让列表接口整表放行，
        // 必须降级为 ISOLATION 过滤（SDK 2.1 用 /isolation-units/{id}/orgs 展开）。
        // 单单元租户保持 ALL 不变（P1：默认单根，行为与 v1.1 一致）。
        // P0-1（性能基线 §4.2）：隔离单元数只做租户级统计表主键点查，不扫 1 万行快照。
        // 只在存在裸 ALL 时才查；查不到 → 按 0 处理（绝不回退到全表 COUNT(DISTINCT)）。
        if (filters.containsKey("ALL")) {
            Integer tenantUnitCount = isolationMapper.selectTenantIsolationUnitCount(tenantId);
            if ((tenantUnitCount == null ? 0 : tenantUnitCount) > 1) {
                String visibleUnitId = isolation.penetrationGrantId != null
                        ? isolation.resourceUnitId : isolation.subjectUnitId;
                filters.put("ALL", CheckDtos.RowFilter.isolation(visibleUnitId));
            }
        }

        if (filters.isEmpty()) {
            return CheckDtos.Response.deny("NO_ROW_SCOPE: 授权存在但未能解析出任何行级范围");
        }

        // ADR-014 E1：扩展点给出显式 id 集合时，只能在此之上<b>再收窄</b>，不能放宽。
        // 两条收紧规则：
        //   1) 资源本身不在集合内 → DENY（点判定直接可证）；
        //   2) 内核范围是整表（ALL / ISOLATION）→ DENY：当前 wire 契约没有"IN 集合"行过滤，
        //      无法把列表语义收窄到集合，宁可拒绝也不下发比扩展意图更宽的过滤条件。
        //      （IN 行过滤属于 S2 的契约变更，不在 S1 偷偷加。）
        SpiContributions.ScopeContribution spiScope = spiContributions.scope();
        if (spiScope.narrowsToIds()) {
            String resourceOrgId = attrs.get("org_id");
            if (resourceOrgId == null || !spiScope.orgIds().contains(resourceOrgId)) {
                return CheckDtos.Response.deny("SPI_SCOPE_MISS: 资源 " + resourceOrgId
                        + " 不在扩展点 ScopeResolver 给出的范围 " + spiScope.orgIds().size()
                        + " 个组织内（收紧）");
            }
            boolean unbounded = filters.values().stream()
                    .anyMatch(filter -> "ALL".equals(filter.op()) || "ISOLATION".equals(filter.op()));
            if (unbounded) {
                return CheckDtos.Response.deny("SPI_SCOPE_UNBOUNDED: 扩展点返回 "
                        + spiScope.orgIds().size() + " 个组织，但内核范围为整表（ALL/ISOLATION），"
                        + "当前契约无法收窄列表语义；按收紧处理（不静默下发更宽的过滤条件）");
            }
        }

        List<CheckDtos.RowFilter> rowFilters = new ArrayList<>(filters.values());
        // v1.3 S3：字段策略与行过滤是**两条独立维度**——这里只按"本次实际命中的角色/权限"
        // 读取字段规则，不参与 filters/roles 合成，也不改 row_filters 的任何一项。
        // 没有任何规则时 FieldPolicyResolver 返回最严全集，绝不是"全部可见"。
        CheckDtos.FieldPolicy fieldPolicy = resolveFieldPolicy(
                tenantId, resourceType, dimensionGrants, asOf, asKnownAt);
        // 契约 v2.0 §5：ALLOW 必须带 scope_policy_hash（本次实际读取的范围策略指纹）。
        // as_of / as_known_at 也一并带上，checkAt 出口会用同一组填充值覆盖，保证"判的是 A、记的是 A"。
        // S3：field_policy 与 row_filters / collection_scope / 时间窗互不干扰，各自独立回带。
        // ADR-019 D10：不新增 reason 前缀；仅在命中岗位来源时追加可读后缀，
        // 让现场在 reason 里就能看出"这条 ALLOW 是岗位给的"。assignment-only 的 reason
        // 与 v1.5 逐字一致（存量行为不变）。
        String reason = "Role:" + String.join(",", roles) + sourceSuffix(grantSources);
        CheckDtos.Response allow = new CheckDtos.Response(DECISION_ALLOW, rowFilters, reason,
                null, false, null, null, false, true, null, null,
                scopePolicyHash(dimensionGrants), asOf, asKnownAt, null, fieldPolicy,
                List.copyOf(grantSources), null, null, null, null);
        // 配额：配额"只拦不报"——按动作校验（§5.4.11），超限改判 DENY。
        CheckDtos.Response afterQuota = applyQuotaGate(tenantId, request, allow, agentTrace, null);
        // 审批闸门：高风险工具在放行前先过审批闸门（普通请求同样适用，契约 §5.2）。
        return applyApprovalGate(tenantId, request, subject, afterQuota, agentTrace, dimensionGrants);
    }

    // ==================================================================================
    // Agent 与委托：Agent 主体 + 委托链（红线：权限取交集，绝不取并集）
    // ==================================================================================

    /**
     * Agent 判定：把"Agent 自己"和"委托人"两侧各算一遍范围，再取<b>交集</b>。
     *
     * <p><b>为什么单独一条方法而不是在 {@link #doCheck} 里插 if：</b>普通请求的合成规则是
     * "单源 + 多视图并集（防漏权）"，Agent 的规则是"两源交集（防放大）"，两者语义相反。
     * 混在同一个循环里，任何一次后续改动都可能让普通请求被动获得交集语义（漏授权）
     * 或让 Agent 获得并集语义（越权）。分开写，两边都能被独立测试盯住。</p>
     *
     * <p><b>点判定（coversResource）为什么必须有：</b>wire 上的 {@code row_filters}
     * 只表达"允许哪些行"，不表达"这次这个资源在不在范围内"。早期版本 的语义是
     * "ALLOW + 范围，交给业务过滤"。但 Agent 场景的红线是"委托人没有的，Agent 也不能有"：
     * 若只回 {@code UNDER(华东)} 却判 ALLOW，调用方很容易把 ALLOW 当成"这次可以"。
     * 因此这里对两侧各做一次"本次资源是否落在该侧范围内"的判定，任一侧不覆盖 → DENY。</p>
     */
    private CheckDtos.Response doCheckAsAgent(CheckDtos.Request request,
                                              SessionResolutionService.ResolvedSubject agent,
                                              SessionResolutionService.ResolvedDimension dimension,
                                              Instant now, Map<String, String> attrs,
                                              IsolationTrace isolation, CollectionTrace collections,
                                              SpiTrace spi, AgentTrace agentTrace) {
        String tenantId = TenantContext.require();
        Instant asOf = effectiveAsOf(request, now);
        Instant asKnownAt = effectiveAsKnownAt(request, now);
        String action = request.action();
        String resourceType = request.resource() == null ? null : request.resource().type();
        String resourceOrgId = attrs.get("org_id");

        // ① 委托解析（NOT_FOUND / EXPIRED → DENY；多条有效 → 400）
        CheckDtos.Response delegationDeny = resolveDelegation(tenantId, request, asOf, asKnownAt, agentTrace);
        if (delegationDeny != null) {
            return delegationDeny;
        }

        CheckDtos.SubjectContext subjectContext = new CheckDtos.SubjectContext(
                agent.assignmentId(), agent.legalEntityId(), agent.orgUnitId(), agent.positionId(),
                null);

        // ② 委托人任职（不做令牌绑定；见 SessionResolutionService#resolveDelegator）
        SessionResolutionService.DelegatorResolution delegatorResolution = sessionResolution.resolveDelegator(
                tenantId, agentTrace.onBehalfOf, agentTrace.actingAssignmentId, asOf, asKnownAt);
        if (delegatorResolution.failed()) {
            if ("AMBIGUOUS_ASSIGNMENT".equals(delegatorResolution.failure())) {
                throw invalidArgument("委托人 " + agentTrace.onBehalfOf + " 在该时点有多条有效任职，"
                                + "无法确定代表哪一条（请在委托行上写明 acting_assignment_id）",
                        AMBIGUOUS_DELEGATOR_ASSIGNMENT,
                        Map.of("on_behalf_of", agentTrace.onBehalfOf,
                                "candidate_assignment_ids",
                                delegatorResolution.candidateAssignmentIds()));
            }
            return agentDeny("DELEGATION_ASSIGNMENT_INVALID: 委托人 " + agentTrace.onBehalfOf
                    + " 的任职不可用（" + delegatorResolution.failure() + "）；委托 "
                    + agentTrace.delegationId + " 指向的任职需要先修数据（Fail-closed）",
                    subjectContext);
        }
        SessionResolutionService.ResolvedSubject delegator = delegatorResolution.subject();

        // ③ 隔离闸门：Agent 与委托人两侧都要过（Agent 无单元时退化并标记 degraded）
        IsolationUnitRow resourceUnit = isolationMapper.selectCurrentIsolationUnit(tenantId, resourceOrgId);
        IsolationUnitRow agentUnit = isolationMapper.selectCurrentIsolationUnit(tenantId, agent.orgUnitId());
        IsolationUnitRow delegatorUnit = isolationMapper.selectCurrentIsolationUnit(
                tenantId, delegator.orgUnitId());
        isolation.resourceUnitId = resourceUnit == null ? null : resourceUnit.getIsolationUnitId();
        isolation.subjectUnitId = agentUnit != null ? agentUnit.getIsolationUnitId()
                : (delegatorUnit == null ? null : delegatorUnit.getIsolationUnitId());

        if (resourceUnit == null) {
            return agentDeny(ISOLATION_UNRESOLVED_PREFIX + "资源的隔离单元无法解析（resource.org_id="
                    + resourceOrgId + "）；不跳过闸门（Fail-closed）", subjectContext);
        }
        if (agentUnit == null && delegatorUnit == null) {
            return agentDeny(ISOLATION_UNRESOLVED_PREFIX + "Agent 与委托人的隔离单元都无法解析（agent.org_unit_id="
                    + agent.orgUnitId() + ", delegator.org_unit_id=" + delegator.orgUnitId()
                    + "）；不跳过闸门（Fail-closed）", subjectContext);
        }
        // 退化不是"静默放宽"：必须回带 degraded=true，让调用方与审计看见这次只做了单侧校验。
        agentTrace.degraded = agentUnit == null;
        if (agentTrace.degraded) {
            subjectContext = new CheckDtos.SubjectContext(agent.assignmentId(), agent.legalEntityId(),
                    agent.orgUnitId(), agent.positionId(), Boolean.TRUE);
        }
        if (agentUnit != null) {
            CheckDtos.Response deny = crossUnitDeny(tenantId, "agent", agentUnit, resourceUnit,
                    resourceType, agent.partyId(), now, isolation);
            if (deny != null) {
                return agentDeny(deny.reason(), subjectContext);
            }
        }
        if (delegatorUnit != null) {
            CheckDtos.Response deny = crossUnitDeny(tenantId, "delegator", delegatorUnit, resourceUnit,
                    resourceType, delegator.partyId(), now, isolation);
            if (deny != null) {
                return agentDeny(deny.reason(), subjectContext);
            }
        }

        // ④ L2 扩展点（沿用普通路径的"闸门令牌 + 唯一调用入口"约束）
        PostIsolationGate postIsolation = IsolationGate.evaluate(
                isolation.subjectUnitId, isolation.resourceUnitId, isolation.penetrationGrantId);
        SpiCallContext spiContext = spiCallContext(tenantId, agent, dimension, request, attrs,
                asOf, asKnownAt);
        SpiContributions spiContributions = postIsolation.spi(spiContributor, spiContext);
        spi.set(spiContributions);
        if (spiContributions.subject().denies()) {
            return agentDeny("SPI_SUBJECT_DEGRADED: " + spiContributions.subject().reason()
                    + "（扩展点不可用一律收紧，不回落内置身份解析）", subjectContext);
        }
        if (spiContributions.scope().denies()) {
            return agentDeny("SPI_SCOPE_"
                    + (spiContributions.scope().degraded() ? "DEGRADED" : "EMPTY")
                    + ": " + spiContributions.scope().reason()
                    + "（扩展点失败/空集一律按空集收紧）", subjectContext);
        }

        // ⑤ 显式拒绝：两侧都要判（任一被显式拒绝 → 整体 DENY）
        String agentExplicit = explicitDenyMapper.match(
                tenantId, agent.partyId(), action, resourceType, resourceOrgId);
        if (agentExplicit != null) {
            return agentDeny(EXPLICIT_DENY_REASON_PREFIX + "Agent " + agent.partyId()
                    + "：" + agentExplicit, subjectContext);
        }
        String delegatorExplicit = explicitDenyMapper.match(
                tenantId, delegator.partyId(), action, resourceType, resourceOrgId);
        if (delegatorExplicit != null) {
            return agentDeny(EXPLICIT_DENY_REASON_PREFIX + "委托人 " + delegator.partyId()
                    + "：" + delegatorExplicit, subjectContext);
        }

        // ⑥ 维度边界（与普通路径同一条规则：没有边界不等于全部）
        if (dimension != null && !dimension.reservedDefault()
                && (dimension.viewId() == null || dimension.viewId().isBlank())) {
            return agentDeny("DIMENSION_NOT_APPLICABLE: 维度 " + dimension.code()
                    + " 未绑定组织视图（scope_dimension.view_id 为空），无法确定该维度的可见集合"
                    + "（Fail-closed）", subjectContext);
        }

        // ⑦ 两侧各算一遍
        SideScope agentScope = computeSideScope(tenantId, "AGENT", agent, dimension, postIsolation,
                spiContext, spi, request, attrs, asOf, asKnownAt, agentUnit);
        if (agentScope.deny != null) {
            return agentDeny(agentScope.deny.reason(), subjectContext);
        }
        SideScope delegatorScope = computeSideScope(tenantId, "DELEGATOR", delegator, dimension,
                postIsolation, spiContext, spi, request, attrs, asOf, asKnownAt, delegatorUnit);
        if (delegatorScope.deny != null) {
            return agentDeny(delegatorScope.deny.reason(), subjectContext);
        }

        // ⑧ 交集前置检查：任一侧为空 / 任一侧覆盖不到本次资源 → DENY（理由必须指明是哪一侧）
        if (!agentScope.anyGrant) {
            return agentDeny("AGENT_NO_GRANT_IN_DIMENSION: Agent " + agent.partyId() + " 在维度 "
                    + dimension.code() + " / 此时点对 " + action + " 无授权（交集必然为空）",
                    subjectContext);
        }
        if (!delegatorScope.anyGrant) {
            return agentDeny("DELEGATOR_NO_GRANT_IN_DIMENSION: 委托人 " + delegator.partyId()
                    + " 在维度 " + dimension.code() + " / 此时点对 " + action + " 无授权"
                    + "（红线：不因 Agent 自身权限更大而放大）", subjectContext);
        }
        if (!agentScope.coversResource) {
            return agentDeny("AGENT_SCOPE_EXCLUDES_RESOURCE: Agent " + agent.partyId()
                    + " 的可见范围不包含本次资源（resource.org_id=" + resourceOrgId + "）",
                    subjectContext);
        }
        if (!delegatorScope.coversResource) {
            return agentDeny("DELEGATOR_SCOPE_EXCLUDES_RESOURCE: 委托人 " + delegator.partyId()
                    + " 的可见范围不包含本次资源（resource.org_id=" + resourceOrgId + "）"
                    + "；红线：Agent 不能替委托人越过委托人自己的边界", subjectContext);
        }

        // ⑨ 交集（严格 DNF：跨形态不可表达 → 交集为空 → DENY）
        Map<String, CheckDtos.RowFilter> intersected =
                intersectFilters(agentScope.filters, delegatorScope.filters);
        if (intersected.isEmpty()) {
            return agentDeny("SCOPE_INTERSECTION_EMPTY: Agent 范围 " + describeFilters(agentScope.filters)
                    + " 与委托人范围 " + describeFilters(delegatorScope.filters)
                    + " 没有共同可表达的过滤条件（取交集，不取并集）", subjectContext);
        }

        // ⑩ 多隔离单元租户：裸 ALL 必须降级为 ISOLATION（与普通路径同一规则）
        if (intersected.containsKey("ALL")) {
            Integer tenantUnitCount = isolationMapper.selectTenantIsolationUnitCount(tenantId);
            if ((tenantUnitCount == null ? 0 : tenantUnitCount) > 1) {
                String visibleUnitId = isolation.penetrationGrantId != null
                        ? isolation.resourceUnitId : isolation.subjectUnitId;
                intersected.put("ALL", CheckDtos.RowFilter.isolation(visibleUnitId));
            }
        }

        List<CheckDtos.RowFilter> rowFilters = new ArrayList<>(intersected.values());
        List<AuthzGrantRow> bothGrants = new ArrayList<>(agentScope.grants);
        bothGrants.addAll(delegatorScope.grants);
        // 字段策略：按"两侧命中的全部授权事实"取最严（FieldPolicyResolver 本身是取最严，
        // 因此传并集就等于传交集的最严结果，不需要再做一次交集）。
        CheckDtos.FieldPolicy fieldPolicy = resolveFieldPolicy(
                tenantId, resourceType, bothGrants, asOf, asKnownAt);
        Set<String> sources = new LinkedHashSet<>(agentScope.sources);
        sources.addAll(delegatorScope.sources);
        String reason = "AgentRole:" + String.join(",", agentScope.roles)
                + " ∩ DelegatorRole:" + String.join(",", delegatorScope.roles)
                + ";Sources:" + String.join(",", sources);
        // ⑪ 参数约束（契约 §5.1）：同侧多规则先按求交表合并，再跨侧求交，最后校验调用方参数。
        //    只在 tool:* 动作上生效（契约 §5.1「适用」）；其它动作即使策略上挂了约束也不拦——
        //    这一点写进交付的"已知限制"，避免"给普通动作挂约束以为会生效"。
        List<CheckDtos.ParamConstraint> paramConstraints = List.of();
        if (request.action() != null && request.action().startsWith(TOOL_ACTION_PREFIX)) {
            // 未装配参数约束能力：独立前缀，不复用 CONFLICT。
            // 理由：CONFLICT 表示"两侧约束冲突"，表示不了"这套判定根本没配约束能力"；
            // 混用会把排查方向带到"是不是某条约束写错了"，而真正的问题是部署缺 bean。
            if (paramConstraintMapper == null) {
                return agentDeny("PARAM_CONSTRAINT_UNSUPPORTED: 本部署未装配参数约束查询"
                        + "（param_constraint mapper 缺失），tool:* 一律拒绝（Fail-closed）",
                        subjectContext);
            }
            ParamConstraintResolver.Outcome constraintOutcome = resolveParamConstraints(
                    tenantId, agentScope, delegatorScope, attrs, asOf, asKnownAt, agentTrace);
            switch (constraintOutcome.result()) {
                case CONFLICT -> {
                    return agentDeny("PARAM_CONSTRAINT_CONFLICT: " + constraintOutcome.failedParam()
                            + "（两侧/同侧约束不可满足：" + constraintOutcome.detail() + "）",
                            subjectContext);
                }
                case MISSING -> {
                    return agentDeny("PARAM_MISSING: " + constraintOutcome.failedParam()
                            + "（已声明参数约束，但 resource.context_attributes 未提供该参数；"
                            + "不传不能绕过约束）", subjectContext);
                }
                case VIOLATED -> {
                    return agentDeny("PARAM_CONSTRAINT_VIOLATED: " + constraintOutcome.failedParam()
                            + "（resource.context_attributes 的值不满足该参数的约束）", subjectContext);
                }
                default -> paramConstraints = constraintOutcome.effective();
            }
        } else {
            agentTrace.paramConstraintsResult = ParamConstraintResolver.Result.NONE.name();
        }

        // 集合计数：交集里若保留了 COLLECTION，取命中该集合的那一侧的计数（两侧同 id@version 时一致）。
        CheckDtos.CollectionScope collectionScope = agentScope.collections.toScope() != null
                ? agentScope.collections.toScope() : delegatorScope.collections.toScope();
        CheckDtos.Response allow = new CheckDtos.Response(DECISION_ALLOW, rowFilters, reason,
                null, false, null, null, false, true, subjectContext, dimension.code(),
                scopePolicyHash(bothGrants), asOf, asKnownAt, collectionScope, fieldPolicy,
                List.copyOf(sources), paramConstraints, null, null, null);
        // 审批闸门：Agent 场景同样要过审批闸门（契约 §5.2：不因子是 Agent 而改变风险判定）。
        // 配额：配额"只拦不报"——Agent 分支同样按动作校验（§5.4.11：不因子是 Agent 而改变）
        CheckDtos.Response afterQuota = applyQuotaGate(tenantId, request, allow, agentTrace,
                agent.partyId());
        return applyApprovalGate(tenantId, request, agent, afterQuota, agentTrace, bothGrants);
    }

    /**
     * 配额闸门（配额，契约 §5.4.3 / §5.4.11）：**只拦不报**。
     *
     * <p>本期只做"超限改判 DENY"，**不向响应加 `quota` 字段**——避免出现
     * "回了 remaining 却不拦"或"有字段但没生效"的中间态。响应字段与写接口在第二阶段接入。</p>
     *
     * <p><b>按动作校验，不按分支校验</b>（§5.4.11）：只要 `action` 命中生效配额就校验，
     * 无论请求是否带 `agent_id` ——否则"去掉一个可选字段就绕过计费"。</p>
     *
     * <p>未命中 policy → 原样放行（§5.4.4 硬规则 4：未配置 = 无限制，绝不 DENY）。</p>
     */
    private CheckDtos.Response applyQuotaGate(String tenantId, CheckDtos.Request request,
                                             CheckDtos.Response allow, AgentTrace agentTrace,
                                             String agentId) {
        if (allow == null || !DECISION_ALLOW.equals(allow.decision())) {
            return allow;
        }
        String action = request == null ? null : request.action();
        if (action == null || !action.startsWith(TOOL_ACTION_PREFIX)) {
            // 第一版只对 tool:* 查配额（与 V37 登记的动作目录一致）；其它动作保持原样。
            // 注意这行必须在"未装配"判断**之前**：装配缺失不该把整个判定拖死。
            return allow;
        }
        if (quotaService == null) {
            // fail-closed：装配不到 ≠ 没有配额（契约 §7.1 的 QUOTA_UNSUPPORTED）。
            // 生产上走构造器注入，缺装配会在启动期失败；这里是运行期兜底，
            // 覆盖测试/反射等非正常装配路径——不能让它静默变成"配额失效"。
            return agentDeny("QUOTA_UNSUPPORTED: " + action, allow.subjectContext());
        }
        String toolName = request.resource() == null ? "" : request.resource().id();
        // principal：agent_id 优先，否则 subject.party_id（契约 §5.4.1）
        String principal = agentId != null && !agentId.isBlank()
                ? agentId
                : (request.subject() == null ? null : request.subject().partyId());
        QuotaService.Info info = quotaService.peek(tenantId, principal, action,
                toolName == null ? "" : toolName);
        if (info == null) {
            return allow;
        }
        if (agentTrace != null) {
            // 契约 §5.4.10：多窗口命中时留痕，便于配置侧自查
            agentTrace.quotaWindowSelected = info.windowKind();
            agentTrace.quotaWindowAmbiguous = info.ambiguous();
            // 契约 §5.4.1 v2.12：命中四级中的哪一级（取证用）
            agentTrace.quotaRuleLevel = info.ruleLevel();
            agentTrace.quotaInfo = info;
        }
        if (!info.wouldExceed()) {
            return allow;
        }
        return agentDeny("QUOTA_EXCEEDED: " + info.reasonDetail(), allow.subjectContext());
    }

    /**
     * 审批闸门（契约 §5.2）：把"已放行"的响应改写成 {@code REQUIRE_APPROVAL}，或原样返回。
     *
     * <p><b>为什么放在"构造完 ALLOW 之后"而不是判定之前</b>：审批不改结论，只改"能不能立刻执行"。
     * 放在这里，{@code row_filters} / {@code field_policy} / {@code scope_policy_hash}
     * 全部已是"若批准后"的最终形态，调用方批完重跑 `/check` 得到的也是同一组范围——
     * 不会出现"批准了但能看的范围变了"。</p>
     *
     * <p><b>为什么建单失败要 DENY</b>：拿不到工单号却回 `REQUIRE_APPROVAL`，调用方会卡在
     * "等审批但无单可等"；回 ALLOW 更糟（绕过审批）。所以 fail-closed。</p>
     */
    private CheckDtos.Response applyApprovalGate(String tenantId, CheckDtos.Request request,
                                                 SessionResolutionService.ResolvedSubject subject,
                                                 CheckDtos.Response allow, AgentTrace agentTrace,
                                                 java.util.List<com.orgauth.authz.infra.AuthzGrantRow> grants) {
        if (approvalGate == null || allow == null || !DECISION_ALLOW.equals(allow.decision())) {
            return allow;
        }
        CheckDtos.Subject subjectFields = request == null ? null : request.subject();
        String agentId = subjectFields == null ? null : trim(subjectFields.agentId());
        String onBehalfOf = subjectFields == null ? null : trim(subjectFields.onBehalfOf());
        ApprovalGate.Result gate = approvalGate.evaluate(
                tenantId, request, subject.partyId(), agentId, onBehalfOf, grants,
                allow.rowFilters(), allow.paramConstraints());
        if (!gate.required()) {
            return allow;
        }
        if (gate.ticketId() == null) {
            return agentDeny("APPROVAL_TICKET_UNAVAILABLE: 高风险评估未能创建或读取审批工单"
                    + "（risk_level=" + gate.riskLevel() + "），拒绝放行（Fail-closed）",
                    allow.subjectContext());
        }
        if (agentTrace != null) {
            agentTrace.approvalRiskLevel = gate.riskLevel();
            agentTrace.approvalTicketId = gate.ticketId();
            agentTrace.approvalExpiresAt = gate.expiresAt();
        }
        String reason = "APPROVAL_REQUIRED: " + gate.riskLevel() + " / " + gate.ticketId();
        return new CheckDtos.Response(DECISION_REQUIRE_APPROVAL, allow.rowFilters(), reason,
                null, false, null, null, false, allow.rowFilterExpandable(),
                allow.subjectContext(), allow.dimension(), allow.scopePolicyHash(),
                allow.asOf(), allow.asKnownAt(), allow.collectionScope(), allow.fieldPolicy(),
                allow.grantSources(), allow.paramConstraints(),
                gate.ticketId(), gate.expiresAt(), null);
    }

    /** 契约 §5.1 的适用前缀：只有工具调用才产出参数约束。 */
    private static final String TOOL_ACTION_PREFIX = "tool:";

    /**
     * 读取两侧约束并求解（契约 §5.1）。
     *
     * <p>两侧原始约束与结论都写进 {@link AgentTrace}：DENY 时响应只回 {@code []}，
     * 但审计必须能回答"当时两侧分别允许什么"（决策 §七.4）。</p>
     */
    private ParamConstraintResolver.Outcome resolveParamConstraints(
            String tenantId, SideScope agentScope, SideScope delegatorScope,
            Map<String, String> attrs, Instant asOf, Instant asKnownAt, AgentTrace agentTrace) {
        List<ParamConstraintRow> agentRows = loadConstraints(tenantId, agentScope.grants, asOf, asKnownAt);
        List<ParamConstraintRow> delegatorRows = loadConstraints(
                tenantId, delegatorScope.grants, asOf, asKnownAt);
        ParamConstraintResolver.Outcome outcome =
                ParamConstraintResolver.resolve(agentRows, delegatorRows, attrs);
        agentTrace.agentParamConstraints = outcome.agentConstraints();
        agentTrace.delegatorParamConstraints = outcome.delegatorConstraints();
        agentTrace.effectiveParamConstraints = outcome.effective();
        agentTrace.paramConstraintsResult = outcome.result().name();
        agentTrace.paramConstraintsFailedParam = outcome.failedParam();
        agentTrace.paramConstraintsDetail = outcome.detail();
        return outcome;
    }

    /** 按"本次命中策略"取约束；一次 IN 查询，策略集合为空时直接返回，不发无谓的 SQL。 */
    private List<ParamConstraintRow> loadConstraints(String tenantId, List<AuthzGrantRow> grants,
                                                     Instant asOf, Instant asKnownAt) {
        if (paramConstraintMapper == null || grants == null || grants.isEmpty()) {
            return List.of();
        }
        Set<String> policyIds = new TreeSet<>();
        for (AuthzGrantRow grant : grants) {
            if (grant != null && grant.getPolicyId() != null && !grant.getPolicyId().isBlank()) {
                policyIds.add(grant.getPolicyId());
            }
        }
        if (policyIds.isEmpty()) {
            return List.of();
        }
        List<ParamConstraintRow> rows = paramConstraintMapper.selectApplicable(
                tenantId, List.copyOf(policyIds), asOf, asKnownAt);
        return rows == null ? List.of() : rows;
    }

    /**
     * 单侧（Agent 或委托人）的范围合成：与普通路径的 for 循环同源，但多两件事——
     * <b>覆盖判定</b>（本次资源是否落在该侧范围内）与<b>来源前缀</b>（AGENT:/DELEGATOR:）。
     *
     * <p>刻意复制而不是复用普通路径的循环：普通循环的产物是"并集"，这里要的是"可交集的
     * 单侧集合 + 覆盖结论"。抽成公共方法就得给两边都加参数开关，反而更难保证普通路径不变。</p>
     */
    private SideScope computeSideScope(String tenantId, String label,
                                       SessionResolutionService.ResolvedSubject sideSubject,
                                       SessionResolutionService.ResolvedDimension dimension,
                                       PostIsolationGate gate, SpiCallContext spiContext, SpiTrace spi,
                                       CheckDtos.Request request, Map<String, String> attrs,
                                       Instant asOf, Instant asKnownAt, IsolationUnitRow sideUnit) {
        SideScope scope = new SideScope(label);
        List<AuthzGrantRow> assignmentGrants = mapper.selectGrantsByAssignment(
                tenantId, sideSubject.partyId(), sideSubject.assignmentId(), request.action(),
                asOf, asKnownAt);
        List<AuthzGrantRow> grants = new ArrayList<>();
        if (assignmentGrants != null) {
            grants.addAll(assignmentGrants);
        }
        List<AuthzGrantRow> positionGrants = List.of();
        if (sideSubject.positionId() != null && !sideSubject.positionId().isBlank()) {
            positionGrants = mapper.selectPositionGrantsByAssignment(
                    tenantId, sideSubject.partyId(), sideSubject.assignmentId(),
                    sideSubject.positionId(), request.action(), asOf, asKnownAt);
            if (positionGrants != null) {
                grants.addAll(positionGrants);
            } else {
                positionGrants = List.of();
            }
        }
        List<AuthzGrantRow> dimensionGrants = restrictToDimension(grants, dimension);
        dimensionGrants = applyTimeWindows(gate, spiContributor, spiContext, spi, dimensionGrants);
        scope.grants = dimensionGrants;
        scope.anyGrant = !dimensionGrants.isEmpty();
        for (String source : resolveGrantSources(dimensionGrants, assignmentGrants, positionGrants)) {
            scope.sources.add(label + ":" + source);
        }
        if (!scope.anyGrant) {
            return scope;
        }

        // 集合的可见单元按"本侧"算：拿 Agent 的单元去算委托人的集合可见数会多算。
        IsolationTrace sideIsolation = new IsolationTrace();
        sideIsolation.subjectUnitId = sideUnit == null ? null : sideUnit.getIsolationUnitId();
        // 刻意不叠加穿透：穿透已由闸门单独判定；集合展开是另一条读路径，宁可少算不多算。

        boolean coveredByUnder = false;
        for (AuthzGrantRow grant : dimensionGrants) {
            String ruleType = grant.getScopeRuleType();
            if (ruleType == null) {
                if ("GLOBAL".equals(grant.getScopeType())) {
                    scope.filters.putIfAbsent("ALL", CheckDtos.RowFilter.all());
                    scope.roles.add(grant.getRoleCode());
                    continue;
                }
                scope.deny = CheckDtos.Response.deny("NO_SCOPE_POLICY: " + label + " 侧角色 "
                        + grant.getRoleCode() + " 有空范围策略，拒绝放行");
                return scope;
            }
            switch (ruleType) {
                case "ALL" -> scope.filters.putIfAbsent("ALL", CheckDtos.RowFilter.all());
                case "SELF" -> {
                    String owner = attrs.get("owner_party_id");
                    if (owner == null || owner.isBlank()) {
                        scope.deny = CheckDtos.Response.deny("SELF_ATTR_MISSING: " + label
                                + " 侧策略要求 owner_party_id，但调用方未提供（Fail-closed）");
                        return scope;
                    }
                    scope.filters.putIfAbsent("SELF", CheckDtos.RowFilter.eq("owner_party_id", owner));
                }
                case "ORG_TREE" -> {
                    String orgUnitId = extractOrgUnitId(grant.getScopeRuleValue());
                    if (orgUnitId == null) {
                        continue;
                    }
                    String viewId = grant.getViewId();
                    if (viewId == null || viewId.isBlank()) {
                        scope.deny = CheckDtos.Response.deny("POLICY_MALFORMED: " + label
                                + " 侧 ORG_TREE 策略缺少 view_id（不得以维度视图隐式顶替）");
                        return scope;
                    }
                    String path = mapper.selectOrgPath(tenantId, viewId, orgUnitId, asOf, asKnownAt);
                    if (path == null) {
                        scope.deny = CheckDtos.Response.deny("ORG_TREE_UNRESOLVED: " + label
                                + " 侧策略指向的组织在视图 " + viewId + " 下不存在");
                        return scope;
                    }
                    scope.filters.putIfAbsent("UNDER:" + path, CheckDtos.RowFilter.under(path));
                    if (!coveredByUnder) {
                        // 本次资源在该视图下的路径；只要落在任一条 UNDER 下即算覆盖。
                        String resourcePath = mapper.selectOrgPath(
                                tenantId, viewId, attrs.get("org_id"), asOf, asKnownAt);
                        if (isUnder(resourcePath, path)) {
                            coveredByUnder = true;
                        }
                    }
                }
                case "COLLECTION" -> {
                    String collectionId = extractCollectionId(grant.getScopeRuleValue());
                    if (collectionId == null) {
                        scope.deny = CheckDtos.Response.deny("POLICY_MALFORMED: " + label
                                + " 侧 COLLECTION 策略缺少 collection_id");
                        return scope;
                    }
                    String viewId = grant.getViewId();
                    if (viewId == null || viewId.isBlank()) {
                        scope.deny = CheckDtos.Response.deny("POLICY_MALFORMED: " + label
                                + " 侧 COLLECTION 策略缺少 view_id（不得以维度视图隐式顶替）");
                        return scope;
                    }
                    CheckDtos.Response denied = resolveCollection(tenantId, collectionId, viewId,
                            asOf, asKnownAt, sideIsolation, scope.collections, scope.filters);
                    if (denied != null) {
                        scope.deny = denied;
                        return scope;
                    }
                }
                default -> {
                    scope.deny = CheckDtos.Response.deny("POLICY_UNSUPPORTED: " + label
                            + " 侧策略类型 " + ruleType + " 尚未实现（Fail-closed）");
                    return scope;
                }
            }
            scope.roles.add(grant.getRoleCode());
        }
        // 覆盖结论：整表(ALL) / 本人(SELF，过滤在 owner 上，不限组织) / 组织的 UNDER 命中
        scope.coversResource = scope.filters.containsKey("ALL")
                || scope.filters.containsKey("SELF")
                || coveredByUnder;
        return scope;
    }

    /** 单侧范围合成的中间结果。 */
    private static final class SideScope {
        private final String label;
        private final Map<String, CheckDtos.RowFilter> filters = new LinkedHashMap<>();
        private final Set<String> roles = new TreeSet<>();
        private final Set<String> sources = new LinkedHashSet<>();
        private final CollectionTrace collections = new CollectionTrace();
        private List<AuthzGrantRow> grants = List.of();
        private CheckDtos.Response deny;
        private boolean anyGrant;
        private boolean coversResource = true;

        private SideScope(String label) {
            this.label = label;
        }
    }

    /**
     * 两侧过滤条件的交集（严格 DNF：只交"同形态"的条件）。
     *
     * <p><b>为什么不能"取较窄的一侧"：</b>{@code row_filters} 是 OR 列表，语义是
     * "这些条件之任一成立即可"。取较窄的一侧会丢掉另一侧的约束，等于把交集退化成
     * "看起来更严格"——那正是越权的经典成因。只有能<b>同时</b>满足两侧的条件才留下：
     * <ul>
     *   <li>{@code ALL ∩ X = X}（ALL 是恒等元）；</li>
     *   <li>{@code UNDER(a) ∩ UNDER(b)} = 更深的那棵（嵌套时），否则无交集；</li>
     *   <li>{@code SELF / COLLECTION / ISOLATION} 必须完全相同；</li>
     *   <li>跨形态（如 {@code SELF ∩ UNDER}）在现有 wire 上无法表达 AND → 视为无交集。</li>
     * </ul>
     */
    private static Map<String, CheckDtos.RowFilter> intersectFilters(
            Map<String, CheckDtos.RowFilter> agentFilters,
            Map<String, CheckDtos.RowFilter> delegatorFilters) {
        Map<String, CheckDtos.RowFilter> out = new LinkedHashMap<>();
        for (CheckDtos.RowFilter left : agentFilters.values()) {
            for (CheckDtos.RowFilter right : delegatorFilters.values()) {
                CheckDtos.RowFilter merged = intersectFilter(left, right);
                if (merged != null) {
                    out.putIfAbsent(merged.op() + ":" + merged.field() + ":" + merged.value(), merged);
                }
            }
        }
        return out;
    }

    private static CheckDtos.RowFilter intersectFilter(CheckDtos.RowFilter left, CheckDtos.RowFilter right) {
        boolean leftAll = "ALL".equals(left.op());
        boolean rightAll = "ALL".equals(right.op());
        if (leftAll) {
            return rightAll ? CheckDtos.RowFilter.all() : right;
        }
        if (rightAll) {
            return left;
        }
        if (!left.op().equals(right.op())) {
            return null;
        }
        return switch (left.op()) {
            case "UNDER" -> {
                if (isUnder(left.value(), right.value())) {
                    yield left;
                }
                if (isUnder(right.value(), left.value())) {
                    yield right;
                }
                yield null;
            }
            case "EQ" -> left.field().equals(right.field())
                    && java.util.Objects.equals(left.value(), right.value()) ? left : null;
            case "COLLECTION", "ISOLATION" ->
                    java.util.Objects.equals(left.value(), right.value()) ? left : null;
            default -> null;
        };
    }

    /** ltree 语义的"是否在子树下"：相等或前缀（以 '.' 分段，避免 A.B 命中 A.BC）。 */
    private static boolean isUnder(String childPath, String ancestorPath) {
        if (childPath == null || ancestorPath == null) {
            return false;
        }
        return childPath.equals(ancestorPath) || childPath.startsWith(ancestorPath + ".");
    }

    private static String describeFilters(Map<String, CheckDtos.RowFilter> filters) {
        if (filters.isEmpty()) {
            return "[]";
        }
        List<String> parts = new ArrayList<>();
        for (CheckDtos.RowFilter filter : filters.values()) {
            parts.add(filter.op() + (filter.value() == null ? "" : "(" + filter.value() + ")"));
        }
        return parts.toString();
    }

    /**
     * 单侧隔离闸门：与普通路径的闸门判定<b>同一条规则</b>，但把"哪一侧"写进 reason。
     *
     * <p>穿透授权按<b>该侧自己的 party</b> 查：Agent 的穿透授权不能替委托人使用——
     * 否则"Agent 有集团穿透"就等于"委托人自动拥有穿透"，又是一次放大。</p>
     */
    private CheckDtos.Response crossUnitDeny(String tenantId, String sideLabel,
                                             IsolationUnitRow sideUnit, IsolationUnitRow resourceUnit,
                                             String resourceType, String partyId, Instant now,
                                             IsolationTrace isolation) {
        if (sideUnit.getIsolationUnitId().equals(resourceUnit.getIsolationUnitId())) {
            return null;
        }
        PenetrationGrantRow penetration = isolationMapper.selectPenetrationGrant(
                tenantId, partyId, resourceUnit.getIsolationPath(), resourceType, now);
        if (penetration == null) {
            return CheckDtos.Response.deny(ISOLATION_CROSS_UNIT_PREFIX
                    + sideLabel + "=" + sideUnit.getIsolationUnitId()
                    + ", resource=" + resourceUnit.getIsolationUnitId()
                    + "（该侧无有效穿透授权；两侧都要过闸门）");
        }
        isolation.penetrationGrantId = penetration.getGrantId();
        isolation.penetrationReason = penetration.getReason();
        isolation.penetrationApprovedBy = penetration.getApprovedBy();
        return null;
    }

    /** Agent 场景的 DENY：必须带 subject_context（200 恒有），否则调用方分不清"无权"与"问错人"。 */
    private static CheckDtos.Response agentDeny(String reason, CheckDtos.SubjectContext subjectContext) {
        return new CheckDtos.Response("DENY", List.of(), reason, null, false, null, null,
                false, true, subjectContext, null, null, null, null);
    }

    /**
     * v1.3 S3：读取并合成字段策略。
     *
     * <p><b>只消费"本次判定实际命中的授权事实"</b>：角色 ID / 权限 ID 均来自
     * {@code dimensionGrants}（已过隔离闸门、显式拒绝、维度边界与时间窗）。没有参与
     * 本次判定的角色，其字段规则不会生效——与权限本身同一口径。</p>
     *
     * <p><b>任何不确定都收紧</b>：mapper 未装配、resource_type 为空、没有任何 role/permission
     * 可匹配、查询结果为空，全部返回 {@code fields=[] + uncovered=HIDDEN}。查询抛异常时
     * 不吞掉（判定整体失败），也绝不回落到"全部可见"。</p>
     */
    private CheckDtos.FieldPolicy resolveFieldPolicy(String tenantId, String resourceType,
                                                     List<AuthzGrantRow> grants,
                                                     Instant asOf, Instant asKnownAt) {
        if (fieldAccessRuleMapper == null || resourceType == null || resourceType.isBlank()
                || grants == null || grants.isEmpty()) {
            return FieldPolicyResolver.strict();
        }
        Set<String> roleIds = new TreeSet<>();
        Set<String> permissionIds = new TreeSet<>();
        for (AuthzGrantRow grant : grants) {
            if (grant == null) {
                continue;
            }
            if (grant.getRoleId() != null && !grant.getRoleId().isBlank()) {
                roleIds.add(grant.getRoleId());
            }
            if (grant.getPermissionId() != null && !grant.getPermissionId().isBlank()) {
                permissionIds.add(grant.getPermissionId());
            }
        }
        if (roleIds.isEmpty() && permissionIds.isEmpty()) {
            return FieldPolicyResolver.strict();
        }
        List<FieldAccessRuleRow> rules = fieldAccessRuleMapper.selectApplicableRules(
                tenantId, resourceType, List.copyOf(roleIds), List.copyOf(permissionIds),
                asOf, asKnownAt);
        return FieldPolicyResolver.resolve(rules);
    }

    /**
     * 按时间窗剔除不生效的授权行（v1.3 S2）。
     *
     * <p><b>三条硬语义</b>：
     * <ol>
     *   <li>求值时点只用 {@code context.as_of}（由 {@link SpiCallContext#asOf()} 传给求值器），
     *       不取系统当前时间——历史回放必须得到历史答案；</li>
     *   <li>未命中 / 非法 / 超时 / 没有求值器 → 该条授权<b>不贡献权限</b>，不是整单 DENY；
     *       其余没有时间窗的授权行照常参与合成；</li>
     *   <li>同一条表达式在本次判定内只求值一次（同一 as_of 下结果必然相同），
     *       但每次真实求值的耗时与结果都进 {@code spi_used}。</li>
     * </ol>
     *
     * <p>时间窗规则挂在 {@code role_assignment.time_window}，一行规则对应一条授权关系，
     * 不按天展开、不生成授权记录；本方法只过滤内存中的行，不写库。</p>
     */
    private static List<AuthzGrantRow> applyTimeWindows(PostIsolationGate postIsolation,
                                                        SpiContributor contributor,
                                                        SpiCallContext context,
                                                        SpiTrace spi,
                                                        List<AuthzGrantRow> grants) {
        if (grants == null || grants.isEmpty()) {
            return List.of();
        }
        List<AuthzGrantRow> effective = new ArrayList<>(grants.size());
        Map<String, SpiContributions.ConditionContribution> evaluated = new LinkedHashMap<>();
        for (AuthzGrantRow grant : grants) {
            if (grant == null) {
                continue;
            }
            String expression = grant.getTimeWindow();
            if (expression == null || expression.isBlank()) {
                effective.add(grant);
                continue;
            }
            SpiContributions.ConditionContribution condition = evaluated.get(expression);
            if (condition == null) {
                SpiContributions result = postIsolation.condition(contributor, context, expression);
                spi.add(result.audits());
                condition = result.condition();
                evaluated.put(expression, condition);
            }
            // absent 也必须收紧：非空时间窗却没有求值器，等于"时间窗不存在"，是收宽。
            if (condition.absent() || condition.degraded() || !condition.value()) {
                continue;
            }
            effective.add(grant);
        }
        return effective;
    }

    /**
     * 契约 v2.0 §6-M9 / §7：租户只从令牌解析。
     *
     * <p>body 带 {@code tenant_id} 且与令牌租户不一致 → <b>403 {@code TS-AUTH-1002}</b>
     * （不是参数错误 400，也不是 200 DENY）；一致时忽略该字段，不拿它做查询条件。</p>
     */
    private static void requireBodyTenantMatchesToken(CheckDtos.Request request) {
        if (request == null || request.tenantId() == null) {
            return;
        }
        String tenantId = TenantContext.require();
        if (!request.tenantId().equals(tenantId)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", "TENANT_MISMATCH");
            data.put("field", "tenant_id");
            throw new BizException(AuthErrorCode.FORBIDDEN,
                    "请求体 tenant_id 与令牌租户不一致：租户只能从令牌解析，body 不得指定", data);
        }
    }

    /**
     * 契约 §6.1：OrgAuth不反查业务数据，资源归属必须由调用方在 context_attributes 里给。
     * 可选优化：如果业务方已把资源归属写入 resource_ownership，则这里补齐；查不到仍 fail-closed。
     */
    private Map<String, String> resolveResourceAttributes(String tenantId, CheckDtos.Request request) {
        Map<String, String> attrs = request == null || request.resource() == null
                || request.resource().contextAttributes() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(request.resource().contextAttributes());
        if ((!attrs.containsKey("org_id") || attrs.get("org_id") == null || attrs.get("org_id").isBlank())
                && request != null && request.resource() != null && request.resource().type() != null
                && request.resource().id() != null) {
            Map<String, Object> ownership = ownershipMapper.find(
                    tenantId, request.resource().type(), request.resource().id());
            if (ownership != null) {
                Object org = ownership.get("org_id");
                Object owner = ownership.get("owner_party_id");
                if (org != null && !String.valueOf(org).isBlank()) attrs.put("org_id", String.valueOf(org));
                if (owner != null && !String.valueOf(owner).isBlank()
                        && !attrs.containsKey("owner_party_id")) {
                    attrs.put("owner_party_id", String.valueOf(owner));
                }
            }
        }
        return attrs;
    }

    /**
     * 资源归属缺失：契约 v2.0 §1 / §6-M8 / §7 要求 <b>400 {@code TS-AUTHZ-1001}</b>，
     * 并在 {@code data.missing_fields[]} 里给出可执行修复的字段路径——不是 200 DENY，
     * 否则调用方无法区分"没权限"与"请求缺字段"。
     */
    private static void requireResourceOrgId(Map<String, String> attrs) {
        if (!attrs.containsKey("org_id") || attrs.get("org_id") == null || attrs.get("org_id").isBlank()) {
            throw BizException.withData(AuthzErrorCode.CONTEXT_INCOMPLETE,
                    "缺少 resource.context_attributes.org_id（资源归属缺失，拒绝判定）",
                    Map.of("missing_fields", List.of("resource.context_attributes.org_id")));
        }
    }

    /**
     * Agent 主体（Agent 与委托）的<b>请求级校验</b>：只负责"形状对不对"，不查库、不下判定。
     *
     * <p>三条规则，全部 400 + {@code TS-COM-9001} + {@code data.reason}（不新增对外契约码）：</p>
     * <ol>
     *   <li>{@code agent_id} 有、{@code on_behalf_of} 空 → {@code MISSING_ON_BEHALF_OF}：
     *       Agent 必须声明"代表谁"，否则无法把权限收窄到委托人的交集；</li>
     *   <li>{@code on_behalf_of} 有、{@code agent_id} 空 → {@code ON_BEHALF_OF_WITHOUT_AGENT_ID}：
     *       不传 Agent 时它就是一句没有主体的话，静默忽略等于让调用方误以为生效了；</li>
     *   <li>{@code party_id} 空 → 走 {@code TS-AUTHZ-1001}（与普通请求同一条）：调用方身份必须显式给出。</li>
     * </ol>
     *
     * <p><b>{@code party_id} 与 {@code agent_id} 允许不同</b>（P0 放宽）：典型场景是
     * "服务账号 P-SVC 调 Agent P-AGENT1"。但两者必须落在<b>同一个隔离单元</b>——跨单元的
     * 代声明等于让一个单元的账号去驱动另一个单元的主体，仍然是 400 {@code AGENT_SUBJECT_MISMATCH}。
     * 该比对需要查库，因此放在 {@link #requireAgentCallerIdentity} 里做，不在本方法。</p>
     *
     * <p>为什么放在解析任职之前：这些是请求缺陷，先于任何查库暴露，才能让 reason 不被
     * 1005/1006 这类"任职"错误盖掉。</p>
     */
    private static void validateAgentSubject(CheckDtos.Request request) {
        CheckDtos.Subject subject = request == null ? null : request.subject();
        if (subject == null) {
            return;
        }
        String agentId = trim(subject.agentId());
        String onBehalfOf = trim(subject.onBehalfOf());
        if (agentId == null) {
            if (onBehalfOf != null) {
                throw invalidArgument("subject.on_behalf_of 必须与 subject.agent_id 同时出现"
                                + "（只声明代表谁、不声明谁在代表，无法判定）",
                        ON_BEHALF_OF_WITHOUT_AGENT_ID, Map.of(
                                "invalid_fields", List.of("subject.on_behalf_of"),
                                "missing_fields", List.of("subject.agent_id")));
            }
            return;
        }
        if (onBehalfOf == null) {
            throw invalidArgument("subject.agent_id 存在时必须同时提供 subject.on_behalf_of"
                            + "（Agent 必须声明代表谁；不会默认代表任何人）",
                    MISSING_ON_BEHALF_OF, Map.of(
                            "invalid_fields", List.of("subject.on_behalf_of"),
                            "agent_id", agentId));
        }
        if (trim(subject.partyId()) == null) {
            // 与 resolveParty 的既有口径一致：调用方身份必须显式给出。
            throw BizException.withData(AuthzErrorCode.CONTEXT_INCOMPLETE,
                    "subject.party_id 不能为空（identity 必须由令牌主体给出）",
                    Map.of("missing_fields", List.of("subject.party_id")));
        }
    }

    /**
     * 调用方身份校验（P0）：{@code party_id}（调用方）与 {@code agent_id}（判定主体）
     * 允许不同，但必须属于同一个隔离单元。
     *
     * <p><b>为什么需要这道检查：</b>放宽"两者必须相等"之后，新的风险是跨单元代声明——
     * 一个 {@code IU-PLANT-A} 里的服务账号，声明自己是 {@code IU-PLANT-B} 里的 Agent。
     * 隔离是硬边界，这类声明必须在判定之前拒绝，而不是靠后续的范围计算"碰巧"挡住。</p>
     *
     * <p><b>为什么两侧都要能解析出单元才放行：</b>Fail-closed。查不到调用方单元
     * （服务账号没有任何任职）时，"无法证明同单元"与"跨单元"在安全上是同一件事。
     * 服务账号应挂在它服务的那个单元里——这是数据问题，不是判定层该猜的事。</p>
     *
     * <p>只在两者不同时才执行：{@code party_id == agent_id} 的常见形态零额外查询。</p>
     */
    private void requireAgentCallerIdentity(String tenantId, CheckDtos.Request request,
                                            Instant asOf, Instant asKnownAt) {
        CheckDtos.Subject subject = request == null ? null : request.subject();
        if (subject == null) {
            return;
        }
        String agentId = trim(subject.agentId());
        String partyId = trim(subject.partyId());
        if (agentId == null || partyId == null) {
            return;
        }
        // 令牌必须能代表声明的调用方（与普通请求同一条规则，只是放在了 Agent 分支里）。
        sessionResolution.assertTokenRepresents(partyId);
        if (partyId.equals(agentId)) {
            return;
        }
        SessionResolutionService.DelegatorResolution caller =
                sessionResolution.resolveDelegator(tenantId, partyId, null, asOf, asKnownAt);
        SessionResolutionService.DelegatorResolution agent =
                sessionResolution.resolveDelegator(tenantId, agentId, null, asOf, asKnownAt);
        if (caller.failed() || agent.failed()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", AGENT_SUBJECT_MISMATCH);
            data.put("party_id", partyId);
            data.put("agent_id", agentId);
            data.put("party_resolution", caller.failure());
            data.put("agent_resolution", agent.failure());
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "无法证明调用方 " + partyId + " 与 Agent " + agentId + " 属于同一隔离单元"
                            + "（调用方解析=" + caller.failure() + "，Agent 解析=" + agent.failure()
                            + "）；两者必须都能解析出隔离单元且相同（Fail-closed）",
                    data);
        }
        IsolationUnitRow callerUnit = isolationMapper.selectCurrentIsolationUnit(
                tenantId, caller.subject().orgUnitId());
        IsolationUnitRow agentUnit = isolationMapper.selectCurrentIsolationUnit(
                tenantId, agent.subject().orgUnitId());
        String callerUnitId = callerUnit == null ? null : callerUnit.getIsolationUnitId();
        String agentUnitId = agentUnit == null ? null : agentUnit.getIsolationUnitId();
        if (callerUnitId == null || agentUnitId == null) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", AGENT_SUBJECT_MISMATCH);
            data.put("party_id", partyId);
            data.put("agent_id", agentId);
            data.put("party_isolation_unit", callerUnitId);
            data.put("agent_isolation_unit", agentUnitId);
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "调用方 " + partyId + " 或 Agent " + agentId + " 解析不到隔离单元"
                            + "（party=" + callerUnitId + ", agent=" + agentUnitId
                            + "）；无法证明同单元即拒绝（Fail-closed）",
                    data);
        }
        if (!callerUnitId.equals(agentUnitId)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", AGENT_SUBJECT_MISMATCH);
            data.put("party_id", partyId);
            data.put("agent_id", agentId);
            data.put("party_isolation_unit", callerUnitId);
            data.put("agent_isolation_unit", agentUnitId);
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "调用方 " + partyId + "（单元 " + callerUnitId + "）与 Agent " + agentId
                            + "（单元 " + agentUnitId + "）不在同一个隔离单元；跨单元代声明一律拒绝",
                    data);
        }
    }

    private static BizException invalidArgument(String detail, String reason, Map<String, Object> extra) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        data.putAll(extra);
        return BizException.withData(KernelErrorCode.INVALID_ARGUMENT, detail, data);
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isAgentRequest(CheckDtos.Request request) {
        CheckDtos.Subject subject = request == null ? null : request.subject();
        return subject != null && trim(subject.agentId()) != null;
    }

    /**
     * 解析本次请求命中的委托（Agent 与委托）。
     *
     * <p><b>判定顺序（fail-closed）：</b>
     * <ol>
     *   <li>一条候选都没有 → DENY {@code DELEGATION_NOT_FOUND}（200，不是 400：
     *       这是"没有权限"而不是"请求写错了"）；</li>
     *   <li>有候选但都不在 {@code as_of} 的有效期内 → DENY {@code DELEGATION_EXPIRED}；</li>
     *   <li>同一时点有多条有效 → 400 {@code AMBIGUOUS_DELEGATION}（请求缺陷：
     *       调用方/管理员必须先把委托数据理清，引擎不替你挑一条——挑一条就是猜）。</li>
     * </ol>
     *
     * @return {@code null} 表示解析成功（结果写入 {@code out}）；否则返回应当直接下发的 DENY 响应
     */
    private CheckDtos.Response resolveDelegation(String tenantId, CheckDtos.Request request,
                                                 Instant asOf, Instant asKnownAt, AgentTrace out) {
        CheckDtos.Subject subject = request.subject();
        String agentId = trim(subject.agentId());
        String onBehalfOf = trim(subject.onBehalfOf());
        out.agentId = agentId;
        out.onBehalfOf = onBehalfOf;

        if (agentDelegationMapper == null) {
            return CheckDtos.Response.deny("AGENT_SUBJECT_UNSUPPORTED: 本部署未装配委托查询"
                    + "（agent_delegation mapper 缺失），拒绝按 Agent 判定（Fail-closed）");
        }
        List<AgentDelegationRow> candidates =
                agentDelegationMapper.selectCandidates(tenantId, agentId, onBehalfOf, asKnownAt);
        if (candidates == null || candidates.isEmpty()) {
            return CheckDtos.Response.deny("DELEGATION_NOT_FOUND: Agent " + agentId
                    + " 没有代表 " + onBehalfOf + " 的有效委托（as_of=" + asOf + "）；"
                    + "先建委托再调用，不回落为普通主体判定");
        }
        List<AgentDelegationRow> effective = new ArrayList<>();
        for (AgentDelegationRow row : candidates) {
            if (row.effectiveAt(asOf)) {
                effective.add(row);
            }
        }
        if (effective.isEmpty()) {
            AgentDelegationRow latest = candidates.get(0);
            return CheckDtos.Response.deny("DELEGATION_EXPIRED: Agent " + agentId + " 代表 "
                    + onBehalfOf + " 的委托在 as_of=" + asOf + " 不在有效期"
                    + "（最近一条 " + latest.getDelegationId() + " 的有效期是 ["
                    + latest.getValidFrom() + ", " + latest.getValidTo() + ")）");
        }
        if (effective.size() > 1) {
            List<String> ids = new ArrayList<>();
            for (AgentDelegationRow row : effective) {
                ids.add(row.getDelegationId());
            }
            throw invalidArgument("同一时点存在 " + effective.size() + " 条有效委托，无法确定用哪一条"
                            + "（引擎不替你挑一条：挑错了就是一次越权）",
                    AMBIGUOUS_DELEGATION, Map.of("candidate_delegation_ids", ids));
        }
        AgentDelegationRow chosen = effective.get(0);
        out.delegationId = chosen.getDelegationId();
        out.actingAssignmentId = trim(chosen.getActingAssignmentId());
        return null;
    }

    /**
     * 一次判定内的 Agent 留痕：既用于决策日志的三列，也用于 {@code subject_context.degraded}。
     *
     * <p>为什么不塞进 {@link CheckDtos.Response}：三列是**审计事实**，不是契约字段。
     * 回给调用方的只有 {@code subject_context.degraded} 一个布尔（且只在 Agent 场景出现）。</p>
     */
    private static final class AgentTrace {
        private String agentId;
        private String onBehalfOf;
        private String delegationId;
        private String actingAssignmentId;
        private boolean degraded;
        // 参数约束：参数约束留痕。DENY 时响应只给 []，但日志必须能回答"两侧分别允许什么"。
        private List<CheckDtos.ParamConstraint> agentParamConstraints;
        private List<CheckDtos.ParamConstraint> delegatorParamConstraints;
        private List<CheckDtos.ParamConstraint> effectiveParamConstraints;
        private String paramConstraintsResult;
        // 配额：配额窗口留痕（契约 §5.4.10：多窗口命中时标记，便于配置侧自查）
        private String quotaWindowSelected;
        private boolean quotaWindowAmbiguous;
        /** 契约 §5.4.1 v2.12：命中的配额规则级别（1..4；0 = 未命中，不写 payload）。 */
        private int quotaRuleLevel;
        /** 配额：本次判定的配额快照（仅用于响应装配；不进日志结构）。 */
        private QuotaService.Info quotaInfo;
        // 审批闸门：审批留痕（log 列 + payload）。
        private String approvalRiskLevel;
        private String approvalTicketId;
        private java.time.Instant approvalExpiresAt;
        private String paramConstraintsFailedParam;
        private String paramConstraintsDetail;
    }

    /**
     * 时点参数合法性（契约 v1.1 §0.4 真值表）。{@code now} 必须是本次判定/本批共用时刻，
     * 这样"as_known_at 晚于当前时间"的判断不会被多次取时间拉开缝隙。
     */
    private static void validateTemporal(CheckDtos.Request request, Instant now) {
        CheckDtos.Context context = request == null ? null : request.context();
        if (context == null) {
            return;
        }
        if (context.asOf() == null && context.asKnownAt() != null) {
            throw new BizException(TemporalErrorCode.AS_OF_REQUIRED,
                    "只传 as_known_at 而不传 as_of 没有业务含义");
        }
        if (context.asKnownAt() != null && context.asKnownAt().isAfter(now)) {
            throw new BizException(TemporalErrorCode.AS_KNOWN_AT_IN_FUTURE,
                    "as_known_at 不能晚于当前时间：不允许预知未来");
        }
    }

    /**
     * 本次判定实际使用的业务时点：未传时按契约 v1.1 §0.4 填 {@code now}。
     * 日志与判定必须共用这一个方法，避免"判的是 A、记的是原文 B"。
     */
    private static Instant effectiveAsOf(CheckDtos.Request request, Instant now) {
        CheckDtos.Context context = request == null ? null : request.context();
        return context == null || context.asOf() == null ? now : context.asOf();
    }

    /** 本次判定实际使用的认知时点：缺省同样填 {@code now}（不是 NULL，也不是请求原文）。 */
    private static Instant effectiveAsKnownAt(CheckDtos.Request request, Instant now) {
        CheckDtos.Context context = request == null ? null : request.context();
        return context == null || context.asKnownAt() == null ? now : context.asKnownAt();
    }

    /**
     * 按<b>输入是否传时点参数</b>判定路径（契约 v1.1 §0.4 派生 2）：传了 as_of=now 仍是 TEMPORAL，
     * 不能按值是否等于 now 判断，否则"今天的历史查询"会被误分到 FAST。
     */
    private static String decisionPath(CheckDtos.Request request) {
        CheckDtos.Context context = request == null ? null : request.context();
        boolean temporal = context != null && (context.asOf() != null || context.asKnownAt() != null);
        return temporal ? DECISION_PATH_TEMPORAL : DECISION_PATH_FAST;
    }

    /**
     * 一次判定内部的隔离留痕（ADR-015）：
     * 两单元恒记；穿透授权 ID / 理由 / 批准人只在命中时填充。
     *
     * <p>为什么不塞进 {@link CheckDtos.Response}：本任务只要求落决策日志两列与独立审计，
     * 响应契约的 {@code isolation{}} 是另一条 wire 变更，避免顺手扩大改动面。</p>
     */
    private static final class IsolationTrace {
        private String subjectUnitId;
        private String resourceUnitId;
        private String penetrationGrantId;
        private String penetrationReason;
        private String penetrationApprovedBy;
    }

    /**
     * 一次判定内的 L2 扩展点留痕（ADR-014 / v1.3-S1）。
     *
     * <p>只保存"哪些 SPI 真的被调用、耗时多少、是否降级、为什么降级"。
     * 不保存扩展返回的集合成员列表——与 {@code spi_used} 的结构一致：
     * 审计要能回答"谁参与了判定"，但不该把客户的组织清单复制进日志。</p>
     */
    private static final class SpiTrace {
        private SpiContributions contributions;
        /** 逐条授权关系的时间窗求值审计（v1.3 S2）：与主流程 SPI 审计合并写入 spi_used。 */
        private final List<SpiCallAudit> conditionAudits = new ArrayList<>();

        private void set(SpiContributions contributions) {
            this.contributions = contributions;
        }

        private void add(List<SpiCallAudit> audits) {
            if (audits != null && !audits.isEmpty()) {
                conditionAudits.addAll(audits);
            }
        }

        private java.util.List<SpiCallAudit> audits() {
            List<SpiCallAudit> all = new ArrayList<>();
            if (contributions != null) {
                all.addAll(contributions.audits());
            }
            all.addAll(conditionAudits);
            return all;
        }
    }

    /**
     * 构造 SPI 入参：只传内核已解析的只读事实，不传 CheckDtos / Mapper / Entity。
     *
     * <p>维度配置当前传空表：{@code scope_dimension} 的 L1 配置尚未在本层展开
     * （ADR-014 的 v1.0 只落了表）。这不是遗漏，而是不让 S1 顺手引入 L1 语义。</p>
     */
    private static SpiCallContext spiCallContext(String tenantId,
                                                 SessionResolutionService.ResolvedSubject subject,
                                                 SessionResolutionService.ResolvedDimension dimension,
                                                 CheckDtos.Request request,
                                                 Map<String, String> attrs,
                                                 Instant asOf, Instant asKnownAt) {
        return SpiCallContext.forCheck(tenantId,
                dimension == null ? null : dimension.code(),
                new SpiCallContext.SessionFacts(subject.partyId(), subject.assignmentId(),
                        subject.legalEntityId(), subject.orgUnitId()),
                asOf, asKnownAt,
                request == null ? null : request.action(),
                request == null || request.resource() == null ? null : request.resource().type(),
                request == null || request.resource() == null ? null : request.resource().id(),
                attrs);
    }

    /**
     * TS-AUTHZ-1003/1004（契约 v1.1 §0.4）。
     *
     * <p>契约码表 {@code AuthzErrorCode} 不在本次改动范围内，先收敛在服务内；
     * 统一迁入码表时应删除本枚举并保持字符串不变。</p>
     */
    private enum TemporalErrorCode implements ErrorCode {
        AS_OF_REQUIRED("TS-AUTHZ-1003", "只传 as_known_at 而不传 as_of，时点语义不成立", 400),
        AS_KNOWN_AT_IN_FUTURE("TS-AUTHZ-1004", "as_known_at 不能晚于当前时间", 400);

        private final String code;
        private final String message;
        private final int httpStatus;

        TemporalErrorCode(String code, String message, int httpStatus) {
            this.code = code;
            this.message = message;
            this.httpStatus = httpStatus;
        }

        @Override
        public String code() {
            return code;
        }

        @Override
        public String message() {
            return message;
        }

        @Override
        public int httpStatus() {
            return httpStatus;
        }
    }

    /**
     * 维度边界过滤：只保留"属于本次声明维度"的授权行。
     *
     * <p><b>规则（评审 v1.1 #1 修订后）：</b>
     * <ul>
     *   <li>已配置业务维度且 {@code view_id} 非空 → 策略 {@code view_id} 为空（全视图生效）
     *       或与之相等的行参与判定，其余是别的维度，一律不读；</li>
     *   <li>已配置业务维度且 {@code view_id} 为空 → 调用点已先行 DENY
     *       （{@code DIMENSION_NOT_APPLICABLE}），本方法对空视图返回空集合兜底；</li>
     *   <li>{@code reservedDefault=true}（启用维度数 = 0 时合成）→ 维度轴尚未建立，
     *       保留维度不参与授权，沿用存量"无维度约束"语义（不存在第二个维度，无跨维取宽）。</li>
     * </ul>
     *
     * <p><b>不再按 {@code code == "default"} 识别例外</b>：唯一例外由解析层返回的
     * {@code reservedDefault} 标记表达，代码字符串不参与任何授权分支。</p>
     *
     * <p><b>"没有边界"绝不能被解释成"全部授权"</b>：旧实现在维度 {@code view_id} 为空时
     * 直接 {@code return grants}，等于让其他维度的授权参与判定（跨维取宽，fail-open）。
     * 现在只有"确实是 0 维过渡态"的合成保留维度才不设维度约束。</p>
     *
     * <p><b>这不是"取并集后收窄"</b>：过滤发生在任何范围策略解释之前，跨维度的行从未
     * 参与 filters/roles 的合成，所以不可能出现"D1 ALLOW 让 D2 也变宽"。
     */
    private static List<AuthzGrantRow> restrictToDimension(
            List<AuthzGrantRow> grants, SessionResolutionService.ResolvedDimension dimension) {
        if (grants == null || grants.isEmpty()) {
            return List.of();
        }
        if (dimension == null) {
            return List.of();
        }
        if (dimension.reservedDefault()) {
            // 0 维过渡态：合成 default 仅用于回显，不参与授权——不做维度边界收窄。
            return grants;
        }
        String dimensionView = dimension.viewId();
        if (dimensionView == null || dimensionView.isBlank()) {
            // 已配置维度却没有视图：调用点应已 DENY；这里返回空集兜底，绝不放行全部 grants。
            return List.of();
        }
        List<AuthzGrantRow> scoped = new ArrayList<>();
        for (AuthzGrantRow grant : grants) {
            if (grant == null) {
                continue;
            }
            String grantView = grant.getViewId();
            if (grantView == null || grantView.isBlank() || dimensionView.equals(grantView)) {
                scoped.add(grant);
            }
        }
        return scoped;
    }

    /**
     * 本次判定实际读取的范围策略内容指纹（契约 v2.0 §5：ALLOW 必填）。
     *
     * <p>对"参与合成的授权事实"做规范化排序后再哈希：同一组策略与顺序无关，
     * 但任一列（角色/策略/规则/视图）变化都会改变指纹，SDK 与审计据此对账
     * "这次的 ALLOW 到底读的是哪几条策略"。
     */
    private static String scopePolicyHash(List<AuthzGrantRow> grants) {
        List<String> parts = new ArrayList<>();
        if (grants != null) {
            for (AuthzGrantRow grant : grants) {
                if (grant == null) {
                    continue;
                }
                parts.add(String.join("|", nz(grant.getPolicyId()), nz(grant.getRoleCode()),
                        nz(grant.getScopeType()), nz(grant.getScopeRuleType()),
                        nz(grant.getScopeRuleValue()), nz(grant.getViewId()),
                        // V32：时间窗也是本次 ALLOW 实际读取的授权事实，必须进指纹；
                        // 否则"同一策略、不同班次"两次判定会得到同一个 hash，无法对账。
                        nz(grant.getTimeWindow())));
            }
        }
        java.util.Collections.sort(parts);
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(String.join("\n", parts)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "sha256:" + java.util.HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 是 JVM 必备算法；真取不到也不能让判定失败（判定结果不依赖指纹）。
            return null;
        }
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private String extractOrgUnitId(String ruleValueJson) {
        if (ruleValueJson == null || ruleValueJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(ruleValueJson);
            JsonNode id = node.get("org_unit_id");
            return id == null || id.isNull() ? null : id.asText();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * ADR-016 §5 第 7 步：集合解析（在隔离闸门、显式拒绝、查授权之后）。
     *
     * <p><b>热路径只做 1 次点查 + 1 次计数</b>：{@code selectCollectionForCheck} 取
     * version/member_count，{@code sumVisibleUnitCounts} 按可见单元从 V29 预聚合计数表
     * SUM 1–2 行；<b>不加载成员 id 列表、不扫描成员快照、不读路径快照</b>（D8/P0-2）。
     * 可见集 = 成员 ∩（主体单元 ∪ 穿透目标单元），集合本身永不产生穿透（R3）。</p>
     *
     * @return DENY 响应；解析成功则把 {@code op=COLLECTION} 行过滤加入 {@code filters} 并返回 null
     */
    private CheckDtos.Response resolveCollection(String tenantId, String collectionId, String viewId,
                                                 Instant asOf, Instant asKnownAt,
                                                 IsolationTrace isolation, CollectionTrace collections,
                                                 Map<String, CheckDtos.RowFilter> filters) {
        CollectionRow row = collectionMapper.selectCollectionForCheck(tenantId, collectionId);
        CollectionDescriptor descriptor = new CollectionDescriptor(
                collectionId,
                row == null ? 0 : row.getCurrentVersion(),
                row == null ? 0 : row.getMemberCount(),
                row != null && row.isActive());

        CollectionResolution resolution;
        if (!descriptor.active() || descriptor.currentVersion() <= 0 || descriptor.memberCount() == 0) {
            // 不存在 / 停用 / 未物化 / 空集合：无需查成员快照，也不读 id 列表
            resolution = CollectionResolver.resolve(descriptor, 0);
        } else {
            int visible = collectionMapper.sumVisibleUnitCounts(tenantId, collectionId,
                    descriptor.currentVersion(), visibleIsolationUnits(isolation), viewId);
            resolution = CollectionResolver.resolve(descriptor, visible);
        }
        collections.add(resolution);

        if (resolution.resolved()) {
            String value = collectionId + "@" + resolution.scope().collectionVersion();
            // 同一维度内多个集合取并：key 带 id@version，不会被后一个集合覆盖（§11 P5）
            filters.put("COLLECTION:" + value, CheckDtos.RowFilter.collection(value));
            return null;
        }

        CollectionScope scope = resolution.scope();
        String detail = switch (resolution.status()) {
            case UNRESOLVED -> "集合 " + collectionId
                    + " 不存在、已停用或尚未物化（current_version=0）";
            case EMPTY -> "集合 " + collectionId + " 当前版本成员数为 0";
            case EMPTY_AFTER_ISOLATION -> "集合 " + collectionId + " 的 "
                    + (scope == null ? 0 : scope.reportedCount())
                    + " 个成员全部被隔离单元或策略视图过滤";
            default -> "集合 " + collectionId + " 不可解析";
        };
        return CheckDtos.Response.deny(resolution.reasonPrefix() + detail);
    }

    /**
     * 集合可见单元 = 主体单元 ∪ 本次穿透授权目标单元（D4 / R3）。
     *
     * <p>穿透只能来自 {@code isolation_penetration_grant}（已在第 5 步校验）；
     * 集合自身永远不追加新单元——否则等于给范围来源发跨边界通行证。</p>
     */
    private static List<String> visibleIsolationUnits(IsolationTrace isolation) {
        List<String> units = new ArrayList<>(2);
        if (isolation.subjectUnitId != null) {
            units.add(isolation.subjectUnitId);
        }
        if (isolation.penetrationGrantId != null && isolation.resourceUnitId != null
                && !units.contains(isolation.resourceUnitId)) {
            units.add(isolation.resourceUnitId);
        }
        return units;
    }

    private String extractCollectionId(String ruleValueJson) {
        if (ruleValueJson == null || ruleValueJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(ruleValueJson);
            JsonNode id = node.get("collection_id");
            return id == null || id.isNull() ? null : id.asText();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 一次判定内的集合计数留痕（ADR-016 R1）。
     *
     * <p>只保存 id/version/计数；成员 id 列表从不进入这里——这与 D8「热路径不展开」
     * 是同一个约束的两面。</p>
     */
    private static final class CollectionTrace {
        private final List<CheckDtos.CollectionRef> refs = new ArrayList<>();
        private String primaryId;
        private int primaryVersion;
        private int totalReported;
        private int totalVisible;
        private int totalFiltered;

        private void add(CollectionResolution resolution) {
            CollectionScope scope = resolution.scope();
            if (scope == null) {
                return;
            }
            if (primaryId == null && scope.collectionId() != null) {
                primaryId = scope.collectionId();
                primaryVersion = scope.collectionVersion();
            }
            totalReported += scope.reportedCount();
            totalVisible += scope.visibleCount();
            totalFiltered += scope.filteredOutCount();
            refs.add(new CheckDtos.CollectionRef(scope.collectionId(), scope.collectionVersion(),
                    scope.reportedCount(), scope.visibleCount(), scope.filteredOutCount()));
        }

        private CheckDtos.CollectionScope toScope() {
            if (refs.isEmpty()) {
                return null;
            }
            return new CheckDtos.CollectionScope(totalReported, totalVisible, totalFiltered,
                    List.copyOf(refs));
        }
    }
}
