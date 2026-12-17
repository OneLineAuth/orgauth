package com.orgauth.authz.app;

import com.orgauth.authz.infra.AssignmentSnapshotRow;
import com.orgauth.authz.infra.AuthzSessionMapper;
import com.orgauth.authz.infra.ScopeDimensionRow;
import com.orgauth.common.error.AuthErrorCode;
import com.orgauth.common.error.AuthzErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.ActorContext;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任职会话解析（契约 v2.0 §2）与维度解析（§3，T6）。
 *
 * <p><b>本类唯一的职责是回答"这次请求以哪个任职、哪个维度执行"。</b>
 * 它不产生 decision，也不读授权事实——判定仍由 {@link AuthorizationAppService} 按
 * {@code assignment_id} 完成（不变式 I3：扩展/解析不夺权）。</p>
 *
 * <p><b>三条绝对红线（违反即缺陷，不是"体验优化"）：</b>
 * <ol>
 *   <li>未给 {@code acting_assignment_id} 且有效任职不是恰好 1 条 → 400 1005；</li>
 *   <li>不得回落主职、不得取"最近一条"、不得把多条任职取并集；</li>
 *   <li>给定 {@code acting_assignment_id} 时必须同时校验归属（本人）与双时态有效，
 *       否则 403 1006，且 data.resolution 必须可判定。</li>
 * </ol>
 */
@Service
public class SessionResolutionService {

    /**
     * 契约 v2.0 §3：0 维存量租户的保留维度；仅作迁移兜底，不是"主维度"。
     *
     * <p><b>它只在"启用维度数 = 0 且请求未传 dimension"时合成</b>，仅用于响应回显，
     * 不查库、不参与授权；任何租户都不得把它建成业务维度（创建入口按保留字 400 拒绝）。</p>
     */
    static final String DEFAULT_DIMENSION = "default";

    /** 维度编码格式（与 T1 {@code scope_dimension.dimension_code} 的登记规则一致）。 */
    private static final java.util.regex.Pattern DIMENSION_CODE =
            java.util.regex.Pattern.compile("^[A-Z][A-Z0-9_]*$");

    private final AuthzSessionMapper mapper;

    public SessionResolutionService(AuthzSessionMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 解析本次请求的身份会话。
     *
     * @param request 请求（{@code subject} 优先，{@code principal} 仅过渡）
     * @param asOf    业务时点（已填充实际值，不是请求原文）
     * @param asKnownAt 认知时点（同上）
     */
    public ResolvedSubject resolveSubject(String tenantId, CheckDtos.Request request,
                                          Instant asOf, Instant asKnownAt) {
        PartyAndActing partyAndActing = resolveParty(request);
        String partyId = partyAndActing.partyId();
        String actingAssignmentId = partyAndActing.actingAssignmentId();
        // 评审 v1.1 #3：先把"声明的 subject"钉在令牌主体上，再做任何任职解析。
        // 顺序很重要——先解析再去比对，会让"冒用他人 party 的请求"先触发 1005/1006，
        // 变成一个可探测他人任职状态的入口。
        requireTokenRepresentsSubject(partyId);

        if (actingAssignmentId != null) {
            return resolveExplicitAssignment(tenantId, partyId, actingAssignmentId, asOf, asKnownAt);
        }

        List<AssignmentSnapshotRow> candidates =
                mapper.selectValidAssignments(tenantId, partyId, asOf, asKnownAt);
        // 防御性处理：mapper 契约上已 DISTINCT，这里再按 assignment_id 去重，
        // 避免"同一任职多版本同时命中"把 1 条误判成 ≥2 条（误拒也是缺陷）。
        List<AssignmentSnapshotRow> distinct = distinctByAssignment(candidates);
        if (distinct.size() == 1) {
            return toResolved(partyId, distinct.get(0));
        }

        // 管理员代看（Act as）的会话初始化：一个人员有多条有效任职时，
        // 普通 /check 必须显式指定 acting_assignment_id（契约 §2 红线，不回落主职）。
        // 但代看场景是"以某人身份看系统"，调用方只给了 party；此时若要求先知道
        // 该人的任职 ID 才能看，等于把代看入口变成了任职查询接口。
        // 因此仅在 ActAsContext 生效时取该人的主职作为会话初始任职；仍只读这条
        // 任职自己的真实授权，不做并集、不借用管理员权限。普通 /check 行为不变。
        if (ActAsContext.current() != null && distinct.size() > 1) {
            AssignmentSnapshotRow primary = null;
            for (AssignmentSnapshotRow row : distinct) {
                if (row.isPrimary()) {
                    primary = row;
                    break;
                }
            }
            if (primary != null) {
                return toResolved(partyId, primary);
            }
        }

        // 0 条与 ≥2 条同码不同 resolution，调用方据此决定"补任职"还是"显式指定"。
        List<String> candidateIds = new ArrayList<>();
        for (AssignmentSnapshotRow row : distinct) {
            candidateIds.add(row.getAssignmentId());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("candidate_count", distinct.size());
        data.put("candidate_assignment_ids", candidateIds);
        data.put("resolution", distinct.isEmpty() ? "NONE" : "MULTIPLE");
        throw new BizException(AuthzErrorCode.SUBJECT_UNRESOLVED,
                distinct.isEmpty()
                        ? "该人员在 as_of=" + asOf + " 无任何有效任职，拒绝判定（不回落主职）"
                        : "该人员在 as_of=" + asOf + " 有 " + distinct.size()
                                + " 条有效任职，必须显式指定 subject.acting_assignment_id（不得取并集）",
                data);
    }

    /**
     * 令牌主体校验（可单独调用）：令牌必须能代表 {@code declaredPartyId}。
     *
     * <p><b>为什么公开出来：</b>Agent 场景下"调用方"（{@code subject.party_id}，可能是服务账号）
     * 与"判定主体"（{@code subject.agent_id}）可以是不同的人，而 {@link #resolveSubject}
     * 把令牌校验和任职解析焊在一起了。拆开之后才能做到"令牌校验用调用方、任职解析用 Agent"。</p>
     */
    public void assertTokenRepresents(String declaredPartyId) {
        requireTokenRepresentsSubject(declaredPartyId);
    }

    /**
     * 解析 <b>Agent 主体</b>的会话任职（Agent 与委托）。
     *
     * <p>与 {@link #resolveSubject} 的差别只有一处：<b>不做令牌绑定</b>（令牌代表的是调用方，
     * 不一定是 Agent；绑定由调用方在更外层用 {@link #assertTokenRepresents} 完成）。
     * 三条红线完全相同：不回落主职、不多任职取并集、显式任职要校验归属与双时态有效。</p>
     *
     * @param agentId            Agent 的 party_id（判定主体，不是调用方）
     * @param actingAssignmentId Agent 的会话任职（可空；空则要求恰好一条有效任职）
     */
    public ResolvedSubject resolveAgentSubject(String tenantId, String agentId,
                                               String actingAssignmentId,
                                               Instant asOf, Instant asKnownAt) {
        String agent = trimToNull(agentId);
        if (agent == null) {
            throw missingParty("subject.agent_id");
        }
        String explicit = trimToNull(actingAssignmentId);
        if (explicit != null) {
            return resolveExplicitAssignment(tenantId, agent, explicit, asOf, asKnownAt);
        }
        List<AssignmentSnapshotRow> candidates =
                mapper.selectValidAssignments(tenantId, agent, asOf, asKnownAt);
        List<AssignmentSnapshotRow> distinct = distinctByAssignment(candidates);
        if (distinct.size() == 1) {
            return toResolved(agent, distinct.get(0));
        }
        List<String> candidateIds = new ArrayList<>();
        for (AssignmentSnapshotRow row : distinct) {
            candidateIds.add(row.getAssignmentId());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("candidate_count", distinct.size());
        data.put("candidate_assignment_ids", candidateIds);
        data.put("resolution", distinct.isEmpty() ? "NONE" : "MULTIPLE");
        data.put("agent_id", agent);
        throw new BizException(AuthzErrorCode.SUBJECT_UNRESOLVED,
                distinct.isEmpty()
                        ? "Agent " + agent + " 在 as_of=" + asOf + " 无任何有效任职，拒绝判定（不回落主职）"
                        : "Agent " + agent + " 在 as_of=" + asOf + " 有 " + distinct.size()
                                + " 条有效任职，必须显式指定 subject.acting_assignment_id（不得取并集）",
                data);
    }

    /**
     * 委托人（{@code subject.on_behalf_of}）的任职解析 —— Agent 与委托。
     *
     * <p><b>为什么不能复用 {@link #resolveSubject}：</b>那一条会先做
     * {@code requireTokenRepresentsSubject(partyId)}（令牌必须能代表声明的人）。委托人是
     * <b>被代表的一方</b>，令牌代表的却是 Agent 或服务级 Key，直接复用会把所有 Agent 调用
     * 打成 403。这里只做"这个人这条任职是否有效、是否归属他"，<b>不做令牌绑定</b>——
     * 令牌绑定已经发生在上游对 Agent 主体的解析里。</p>
     *
     * <p><b>为什么返回结果对象而不是抛异常：</b>同一个失败在不同场景要不同的 HTTP 语义：
     * "委托人任职有多条"是请求缺陷（400，让调用方补 delegation.acting_assignment_id），
     * 而"任职不存在/不属于委托人/当时不在职"是判定结论（200 DENY，带可解释 reason）。
     * 抛异常会把两者都逼成同一种。</p>
     *
     * @param explicitAssignmentId 委托行上指定的任职（可空；空则按 as_of 解析唯一有效任职）
     */
    public DelegatorResolution resolveDelegator(String tenantId, String partyId,
                                                String explicitAssignmentId,
                                                Instant asOf, Instant asKnownAt) {
        String counterparty = trimToNull(partyId);
        if (counterparty == null) {
            return DelegatorResolution.fail("MISSING_PARTY", List.of());
        }
        String explicit = trimToNull(explicitAssignmentId);
        if (explicit != null) {
            // 与 resolveExplicitAssignment 同三条红线，只是不做令牌绑定、不抛异常。
            List<AssignmentSnapshotRow> history = mapper.selectAssignmentHistory(tenantId, explicit);
            if (history == null || history.isEmpty()) {
                return DelegatorResolution.fail("ASSIGNMENT_NOT_FOUND", List.of(explicit));
            }
            boolean owned = history.stream().anyMatch(row -> counterparty.equals(row.getPartyId()));
            if (!owned) {
                return DelegatorResolution.fail("ASSIGNMENT_NOT_OWNED", List.of(explicit));
            }
            AssignmentSnapshotRow effective = history.stream()
                    .filter(row -> row.effectiveAt(asOf, asKnownAt))
                    .max(java.util.Comparator.comparingInt(AssignmentSnapshotRow::getVersionNo))
                    .orElse(null);
            if (effective == null) {
                return DelegatorResolution.fail("ASSIGNMENT_NOT_ACTIVE", List.of(explicit));
            }
            return DelegatorResolution.ok(toResolved(counterparty, effective));
        }

        List<AssignmentSnapshotRow> candidates =
                mapper.selectValidAssignments(tenantId, counterparty, asOf, asKnownAt);
        List<AssignmentSnapshotRow> distinct = distinctByAssignment(candidates);
        if (distinct.size() == 1) {
            return DelegatorResolution.ok(toResolved(counterparty, distinct.get(0)));
        }
        List<String> ids = new ArrayList<>();
        for (AssignmentSnapshotRow row : distinct) {
            ids.add(row.getAssignmentId());
        }
        return DelegatorResolution.fail(distinct.isEmpty() ? "NO_ASSIGNMENT" : "AMBIGUOUS_ASSIGNMENT", ids);
    }

    /**
     * 委托人解析结果：成功给 {@code subject}，失败给机器可读的 {@code failure} 码。
     *
     * <p>failure 取值：{@code MISSING_PARTY} / {@code ASSIGNMENT_NOT_FOUND} /
     * {@code ASSIGNMENT_NOT_OWNED} / {@code ASSIGNMENT_NOT_ACTIVE} /
     * {@code NO_ASSIGNMENT} / {@code AMBIGUOUS_ASSIGNMENT}。</p>
     */
    public record DelegatorResolution(ResolvedSubject subject, String failure,
                                      List<String> candidateAssignmentIds) {

        public static DelegatorResolution ok(ResolvedSubject subject) {
            return new DelegatorResolution(subject, null, List.of());
        }

        public static DelegatorResolution fail(String failure, List<String> candidates) {
            return new DelegatorResolution(null, failure, candidates == null ? List.of() : candidates);
        }

        public boolean failed() {
            return subject == null;
        }
    }

    /**
     * 维度解析（契约 v2.0 §3，T6）。
     *
     * <p><b>只有一条规则，不再有 {@code code == "default"} 例外分支：</b>
     * <ol>
     *   <li>请求<b>未传</b> dimension：启用维度数 0 → 合成 {@code default}
     *       （仅响应回显，不查库、不参与授权）；1 → 采用该唯一维度；
     *       ≥2 → 400 {@code TS-AUTHZ-1007}（列出启用维度，禁止回落任何一个）；</li>
     *   <li>请求<b>传了</b> dimension：必须命中一个 {@code is_active=true}
     *       且 {@code view_id} 非空的维度，否则 400 {@code TS-AUTHZ-1008}；</li>
     *   <li>已配置维度的 {@code view_id} 为空：解析成功（N=1 隐式回落到它时）后，
     *       由判定层在查 grants 之前一律 DENY {@code DIMENSION_NOT_APPLICABLE}。</li>
     * </ol>
     *
     * <p>判定层拿到的 {@code reservedDefault=true} 只可能来自第 1 条第一分支，
     * 绝不会来自某条数据库行——保留维度不落库，也不按 code 字符串识别。
     */
    public ResolvedDimension resolveDimension(String tenantId, String requestedDimension) {
        String requested = trimToNull(requestedDimension);
        if (requested != null && !DIMENSION_CODE.matcher(requested).matches()) {
            throw dimensionUnknown(requested);
        }

        List<ScopeDimensionRow> all = mapper.selectDimensions(tenantId);
        // 评审 v1.1 #7（低危）：mapper 返回 null 是数据/映射异常，不是"该租户没有维度"。
        // 旧实现把 null 与空集合同义处理，会静默落进 0 维 default 分支——用一次数据异常
        // 换一次"维度边界消失"，属 fail-open。空集合才是 0 维过渡态的唯一合法形态。
        if (all == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "维度配置读取异常（selectDimension 返回 null）：拒绝按默认维度判定（Fail-closed）");
        }
        List<ScopeDimensionRow> enabled = new ArrayList<>();
        for (ScopeDimensionRow row : all) {
            if (row != null && row.isActive()) {
                enabled.add(row);
            }
        }

        if (requested == null) {
            if (enabled.isEmpty()) {
                // 0 维存量租户：只在响应里回显保留维度；不查 default 行，也不参与授权。
                return new ResolvedDimension(DEFAULT_DIMENSION, null, true);
            }
            if (enabled.size() == 1) {
                return toResolvedDimension(enabled.get(0));
            }
            List<String> codes = new ArrayList<>();
            for (ScopeDimensionRow row : enabled) {
                codes.add(row.getDimensionCode());
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("enabled_dimensions", codes);
            throw new BizException(AuthzErrorCode.DIMENSION_REQUIRED,
                    "该租户启用了 " + enabled.size() + " 个维度，必须显式指定 context.dimension（不回落主维度）",
                    data);
        }

        // 请求传了维度：必须在启用集合里，且该维度必须已绑定视图；
        // 停用行、未知编码、以及任何大小为 "default" 的保留字都不命中 → 1008。
        for (ScopeDimensionRow row : enabled) {
            if (row.getDimensionCode().equals(requested)) {
                if (trimToNull(row.getViewId()) == null) {
                    throw dimensionUnknown(requested);
                }
                return toResolvedDimension(row);
            }
        }
        throw dimensionUnknown(requested);
    }

    private static ResolvedDimension toResolvedDimension(ScopeDimensionRow row) {
        return new ResolvedDimension(row.getDimensionCode(), trimToNull(row.getViewId()), false);
    }

    private ResolvedSubject resolveExplicitAssignment(String tenantId, String partyId,
                                                      String actingAssignmentId,
                                                      Instant asOf, Instant asKnownAt) {
        List<AssignmentSnapshotRow> history =
                mapper.selectAssignmentHistory(tenantId, actingAssignmentId);
        if (history == null || history.isEmpty()) {
            throw actingAssignmentInvalid(actingAssignmentId, "NOT_FOUND",
                    "指定的任职在快照中不存在");
        }
        boolean owned = history.stream()
                .anyMatch(row -> partyId.equals(row.getPartyId()));
        if (!owned) {
            // 不暴露该任职属于谁：只回 NOT_OWNED，避免把他人任职 ID 变成探测接口。
            throw actingAssignmentInvalid(actingAssignmentId, "NOT_OWNED",
                    "指定的任职不属于该人员");
        }
        AssignmentSnapshotRow effective = history.stream()
                .filter(row -> row.effectiveAt(asOf, asKnownAt))
                .max(java.util.Comparator.comparingInt(AssignmentSnapshotRow::getVersionNo))
                .orElse(null);
        if (effective == null) {
            throw actingAssignmentInvalid(actingAssignmentId, "NOT_ACTIVE",
                    "指定的任职在 as_of=" + asOf + " / as_known_at=" + asKnownAt + " 不在职");
        }
        return toResolved(partyId, effective);
    }

    /**
     * 令牌主体必须能代表请求里声明的 {@code subject.party_id}（评审 v1.1 #3，契约 v2.0 §1/M1）。
     *
     * <p><b>两种调用方，规则不同：</b>
     * <ol>
     *   <li><b>令牌携带 party</b>（管理端 / 本地管理员，{@link ActorContext} 已由
     *       {@code AdminAuthFilter} 从已验签的 claims 写入）：{@code subject.party_id}
     *       必须等于该 party，否则 {@code 403 TS-AUTH-1002}。这是"已登录的人不能替别人提问"
     *       的硬约束，绝不能降级成"以 body 为准"；</li>
     *   <li><b>令牌为服务级 API Key（无 party）</b>：允许调用方声明 subject（服务代调用），
     *       但决策日志必须记录 {@code client_id}（{@code CallerContext} 已写入
     *       {@code authz_decision_log.client_id} 与 payload），以便审计按密钥归属追责。
     *       契约 §1 已写明"调用方须已完成终端用户认证"——OrgAuth信任调用方对终端用户的认证结果。</li>
     * </ol>
     *
     * <p>判定依据只看 {@code ActorContext}：它在 dev 模式来自受信网关注入的
     * {@code X-Actor-Id}，在 local 模式来自已验签 Bearer 的 {@code party_id}；
     * 未设置时返回 {@link ActorContext#ANONYMOUS}，代表"令牌没有 party"，走第 2 类规则。
     */
    private static void requireTokenRepresentsSubject(String declaredPartyId) {
        String tokenParty = ActorContext.current();
        if (tokenParty == null || tokenParty.isBlank() || ActorContext.ANONYMOUS.equals(tokenParty)) {
            // 服务级 API Key：无法代表具体人，但调用方必须已完成终端用户认证（契约 §1）。
            return;
        }
        if (declaredPartyId != null && !tokenParty.equals(declaredPartyId)) {
            Map<String, Object> data = new LinkedHashMap<>();
            // 不回显令牌里的 party（避免把它变成"谁的令牌"的探测接口），只说明不匹配。
            data.put("reason", "SUBJECT_NOT_REPRESENTED_BY_TOKEN");
            data.put("field", "subject.party_id");
            throw new BizException(AuthErrorCode.FORBIDDEN,
                    "令牌主体无法代表请求声明的 subject.party_id（契约 v2.0 §1/M1）", data);
        }
    }

    private static PartyAndActing resolveParty(CheckDtos.Request request) {
        if (request == null) {
            throw missingParty("subject.party_id");
        }
        if (request.subject() != null && request.principal() != null) {
            Map<String, Object> data = new LinkedHashMap<>();
            // 契约 §7 对 1001 统一要求 data.missing_fields；并存场景额外给出冲突字段，
            // 让调用方既能按统一形状解析，也能知道该删哪一个。
            data.put("missing_fields", List.of());
            data.put("conflict_fields", List.of("subject", "principal"));
            throw new BizException(AuthzErrorCode.CONTEXT_INCOMPLETE,
                    "subject 与 principal 不能并存（契约 v2.0 §6-M2）", data);
        }
        if (request.subject() != null) {
            String partyId = trimToNull(request.subject().partyId());
            if (partyId == null) {
                throw missingParty("subject.party_id");
            }
            return new PartyAndActing(partyId, trimToNull(request.subject().actingAssignmentId()));
        }
        if (request.principal() != null) {
            String partyId = trimToNull(request.principal().partyId());
            if (partyId == null) {
                throw missingParty("principal.party_id");
            }
            return new PartyAndActing(partyId, null);
        }
        throw missingParty("subject.party_id");
    }

    private static BizException missingParty(String field) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("missing_fields", List.of(field));
        return new BizException(AuthzErrorCode.CONTEXT_INCOMPLETE,
                field + " 不能为空（身份必须由令牌主体给出）", data);
    }

    private static BizException actingAssignmentInvalid(String assignmentId, String resolution,
                                                        String detail) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("acting_assignment_id", assignmentId);
        data.put("resolution", resolution);
        return new BizException(AuthzErrorCode.ACTING_ASSIGNMENT_INVALID, detail, data);
    }

    private static BizException dimensionUnknown(String dimension) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dimension", dimension);
        return new BizException(AuthzErrorCode.DIMENSION_UNKNOWN,
                "维度 " + dimension + " 未知、已停用或不属于该租户", data);
    }

    private static List<AssignmentSnapshotRow> distinctByAssignment(
            List<AssignmentSnapshotRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Map<String, AssignmentSnapshotRow> byId = new LinkedHashMap<>();
        for (AssignmentSnapshotRow row : rows) {
            if (row == null || row.getAssignmentId() == null) {
                continue;
            }
            AssignmentSnapshotRow existing = byId.get(row.getAssignmentId());
            if (existing == null || row.getVersionNo() > existing.getVersionNo()) {
                byId.put(row.getAssignmentId(), row);
            }
        }
        return new ArrayList<>(byId.values());
    }

    private static ResolvedSubject toResolved(String partyId, AssignmentSnapshotRow row) {
        return new ResolvedSubject(partyId, row.getAssignmentId(),
                row.getLegalEntityId(), row.getOrgUnitId(), row.getPositionId());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 本次判定实际采用的任职会话。
     *
     * <p><b>legalEntityId 的取值口径（契约 v2.0 §2-P5）：</b>
     * {@code assignment.legal_entity_id}，为空才继承 {@code org_unit.legal_entity_id}。
     * 继承在<b>写入侧</b>完成（快照消费者按事件 payload 落列，DBA 一次性回填脚本按
     * {@code COALESCE(assignment.legal_entity_id, org_unit.legal_entity_id)} 对齐），
     * 读路径只取快照列，<b>不做跨 schema 回源</b>（ADR-013 / TD-007 边界）。
     * 历史行未回填时为 null，表示"未采集"，不是"法人无限制"；需要的维度由上层按
     * {@code LEGAL_ENTITY_UNRESOLVED} 拒绝（该分支的就绪条件见契约 §10-T9）。
     */
    public record ResolvedSubject(String partyId, String assignmentId,
                                  String legalEntityId, String orgUnitId,
                                  /**
                                   * ADR-019：会话任职快照上的 position_id（可空）。
                                   * 为空 = 该任职无岗位授权来源（零隐式继承）；判定层不得再猜。
                                   * 岗位只能由"本人 + 本人有效任职"推出，不接受请求指定。
                                   */
                                  String positionId) {

        /** 兼容 v1.5 的三参构造（position_id 为空 = 无岗位来源）。 */
        public ResolvedSubject(String partyId, String assignmentId,
                               String legalEntityId, String orgUnitId) {
            this(partyId, assignmentId, legalEntityId, orgUnitId, null);
        }
    }

    /**
     * 本次判定实际采用的维度（口径）。
     *
     * @param code            实际生效的维度编码（0 维租户为合成的 {@code default}），响应回显它；
     * @param viewId          该维度绑定的组织视图；为空表示未绑定视图，判定层必须 DENY；
     * @param reservedDefault 是否由"启用维度数 = 0 且请求未传 dimension"<b>合成</b>的保留维度。
     *                        为 true 时它只用于响应回显，不查库、不参与授权（0 维过渡态）；
     *                        业务维度恒为 false，判定层不得按 {@code code} 字符串识别例外。
     */
    public record ResolvedDimension(String code, String viewId, boolean reservedDefault) {
    }

    private record PartyAndActing(String partyId, String actingAssignmentId) {
    }
}
