package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRow;
import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.IsolationUnitRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.CollectionErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.outbox.OutboxEventWriter;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 集合管理面（ADR-016 §8）：创建 / 列表 / 显式成员增删 / 规则 / 展开。
 *
 * <p><b>不属于本类的职责</b>：判定。集合解析在 {@link AuthorizationAppService} 里按
 * 固定顺序执行；管理面不得反过来影响判定路径，也不得把 {@code code/name} 作为任何
 * 判定输入（R2）。</p>
 *
 * <p><b>写操作同事务</b>：成员/规则变更 → 闭合旧行 + 插新行 → 物化新版本 →
 * 整体切换 → 写 outbox；任一步失败全回滚，不存在「成员改了但版本没切」。</p>
 */
@Service
public class CollectionAppService {

    static final Pattern COLLECTION_CODE_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]*$");
    static final Set<String> RULE_TYPES = Set.of(
            CollectionRuleEvaluator.RULE_ORG_VIEW_SUBTREE,
            CollectionRuleEvaluator.RULE_ORG_VIEW_DEPTH);

    private static final int MAX_CODE_LENGTH = 64;
    private static final int MAX_NAME_LENGTH = 200;

    private final CollectionMapper mapper;
    private final CollectionMaterializationService materialization;
    private final SessionResolutionService sessionResolution;
    private final IsolationMapper isolationMapper;
    private final OutboxEventWriter outboxWriter;
    private final AuditTrail auditTrail;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;

    public CollectionAppService(CollectionMapper mapper,
                                CollectionMaterializationService materialization,
                                SessionResolutionService sessionResolution,
                                IsolationMapper isolationMapper,
                                OutboxEventWriter outboxWriter,
                                AuditTrail auditTrail,
                                IdGenerator idGenerator,
                                ClockProvider clock,
                                ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.materialization = materialization;
        this.sessionResolution = sessionResolution;
        this.isolationMapper = isolationMapper;
        this.outboxWriter = outboxWriter;
        this.auditTrail = auditTrail;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    /**
     * 创建集合：默认启用、{@code current_version=0}（建了但没物化）。
     *
     * <p><b>出现任何额外字段一律 400</b>，{@code type/kind/category} 是被点名的禁用字段
     * （ADR-016 D1）：这类字段一旦被接受，客户语义就会从字段长出来。</p>
     */
    @Transactional
    public CollectionDtos.CollectionView create(CollectionDtos.CreateRequest request) {
        String tenantId = TenantContext.require();
        if (request == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "请求体不能为空");
        }
        Map<String, Object> extra = request.extraFields();
        if (extra != null && !extra.isEmpty()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("forbidden_fields", new ArrayList<>(extra.keySet()));
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "创建集合只接受 collection_code / collection_name；不接受多余字段："
                            + String.join(", ", extra.keySet()), data);
        }

        String code = requireCode(request.getCollectionCode());
        String name = requireName(request.getCollectionName());
        if (mapper.countByCode(tenantId, code) > 0) {
            throw BizException.withData(CollectionErrorCode.COLLECTION_CODE_DUPLICATE,
                    "集合编码已存在：" + code,
                    Map.of("conflict_field", "collection_code", "existing_code", code));
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        String collectionId = idGenerator.nextId();
        mapper.insertCollection(collectionId, tenantId, code, name, actorId, now);
        // 不自动物化：current_version=0 时即使被策略引用也 DENY（§7.1），杜绝「建了但没生效」的窗口。
        auditTrail.record("COLLECTION_CREATE", "COLLECTION", collectionId, null,
                Map.of("collection_code", code, "collection_name", name,
                        "current_version", 0, "member_count", 0, "is_active", true),
                AuditTrail.diff("collection_code", code, "collection_name", name, "is_active", true));

        return new CollectionDtos.CollectionView(collectionId, code, name, 0, 0, true);
    }

    /** 列表：含 member_count / current_version（控制台据此判断是否已物化）。 */
    @Transactional(readOnly = true)
    public List<CollectionDtos.CollectionView> list() {
        String tenantId = TenantContext.require();
        List<CollectionDtos.CollectionView> views = new ArrayList<>();
        List<CollectionRow> rows = mapper.selectCollections(tenantId);
        if (rows != null) {
            for (CollectionRow row : rows) {
                views.add(toView(row));
            }
        }
        return views;
    }

    /**
     * 集合详情：列表字段 + created_at；不存在返回 404（不泄露跨租户存在性）。
     */
    @Transactional(readOnly = true)
    public CollectionDtos.CollectionDetail detail(String collectionId) {
        String tenantId = TenantContext.require();
        CollectionRow row = requireCollection(tenantId, collectionId);
        return new CollectionDtos.CollectionDetail(row.getCollectionId(), row.getCollectionCode(),
                row.getCollectionName(), row.getCurrentVersion(), row.getMemberCount(),
                row.isActive(), row.getCreatedAt());
    }

    /**
     * 显式成员增删：同一事务内「闭合旧行 + 插新行」，随后物化新版本并整体切换。
     *
     * <p>删除不物理删行：闭合 {@code transaction_to} / 置 {@code SUPERSEDED}，
     * 历史版本与回溯链保持不变（ADR-002 / D7）。</p>
     */
    @Transactional
    public CollectionDtos.MemberChangeResult changeMembers(String collectionId,
                                                           CollectionDtos.MemberChangeRequest request) {
        String tenantId = TenantContext.require();
        CollectionRow collection = requireCollection(tenantId, collectionId);
        if (!collection.isActive()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "集合已停用，不能变更成员：" + collection.getCollectionCode());
        }
        if (request == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "请求体不能为空");
        }
        Map<String, Object> extra = request.extraFields();
        if (extra != null && !extra.isEmpty()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("forbidden_fields", new ArrayList<>(extra.keySet()));
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "成员变更只接受 {\"add\":[\"<org_unit_id>\"],\"remove\":[\"<org_unit_id>\"]}；"
                            + "不接受多余字段：" + String.join(", ", extra.keySet()), data);
        }
        List<String> add = normalizeOrgIds(request.add());
        List<String> remove = normalizeOrgIds(request.remove());
        if (add.isEmpty() && remove.isEmpty()) {
            // 「成功但什么都没做」是最坏的契约：调用方会以为成员已变更。
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "成员变更至少需要 add 或 remove 之一非空；"
                            + "期望结构：{\"add\":[\"<org_unit_id>\"],\"remove\":[]}");
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();

        for (String orgUnitId : remove) {
            mapper.closeCurrentExplicitMember(tenantId, collectionId, orgUnitId, actorId, now);
        }
        for (String orgUnitId : add) {
            // 先闭合旧行再插新行：uk_acm_current 保证同一节点只有一条当前认知行
            mapper.closeCurrentExplicitMember(tenantId, collectionId, orgUnitId, actorId, now);
            mapper.insertExplicitMember(idGenerator.nextId(), tenantId, collectionId, orgUnitId,
                    1, actorId, now);
        }

        CollectionMaterializationService.Result snapshot =
                materialization.materialize(tenantId, collectionId);
        publishChanged(collectionId, "MEMBERS", snapshot);
        publishSnapshot(collectionId, snapshot);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("added", add);
        diff.put("removed", remove);
        diff.put("collection_version", snapshot.collectionVersion());
        diff.put("member_count", snapshot.memberCount());
        auditTrail.record("COLLECTION_MEMBERS_CHANGE", "COLLECTION", collectionId, null,
                Map.of("collection_version", snapshot.collectionVersion(),
                        "member_count", snapshot.memberCount()), diff);

        return new CollectionDtos.MemberChangeResult(collectionId, snapshot.collectionVersion(),
                snapshot.memberCount(), add.size(), remove.size(), snapshot.snapshotStatus());
    }

    /**
     * 新增规则：只接受 {@code ORG_VIEW_SUBTREE} / {@code ORG_VIEW_DEPTH}；其它一律 400。
     *
     * <p>规则是「成员来源」，不是业务类型：分类值永远进不了 {@code rule_type}（D1）。</p>
     */
    @Transactional
    public CollectionDtos.RuleResult addRule(String collectionId, CollectionDtos.RuleRequest request) {
        String tenantId = TenantContext.require();
        CollectionRow collection = requireCollection(tenantId, collectionId);
        if (!collection.isActive()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "集合已停用，不能新增规则：" + collection.getCollectionCode());
        }
        if (request == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "请求体不能为空");
        }
        String ruleType = trimToNull(request.ruleType());
        if (ruleType == null || !RULE_TYPES.contains(ruleType)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "rule_type 只允许 ORG_VIEW_SUBTREE / ORG_VIEW_DEPTH：" + request.ruleType());
        }
        String orgUnitId = trimToNull(request.orgUnitId());
        if (orgUnitId == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "org_unit_id 不能为空");
        }
        String viewId = trimToNull(request.viewId());
        if (viewId == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "view_id 不能为空：规则只能在某个组织视图内展开");
        }
        Integer depth = request.depth();
        if (CollectionRuleEvaluator.RULE_ORG_VIEW_DEPTH.equals(ruleType)) {
            if (depth == null || depth < 1) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                        "ORG_VIEW_DEPTH 规则的 depth 必须 >= 1");
            }
        } else if (depth != null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "ORG_VIEW_SUBTREE 规则不接受 depth（不允许隐式层级）");
        }

        String ruleValue;
        try {
            ruleValue = objectMapper.writeValueAsString(
                    request.ruleValue() == null ? Map.of() : request.ruleValue());
        } catch (Exception e) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "rule_value 不是合法 JSON 对象");
        }

        Instant now = clock.now();
        String actorId = ActorContext.current();
        String ruleId = idGenerator.nextId();
        mapper.insertRule(ruleId, tenantId, collectionId, ruleType, orgUnitId, viewId, depth,
                ruleValue, actorId, now);

        CollectionMaterializationService.Result snapshot =
                materialization.materialize(tenantId, collectionId);
        publishChanged(collectionId, "RULE", snapshot);
        publishSnapshot(collectionId, snapshot);

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("rule_type", ruleType);
        after.put("org_unit_id", orgUnitId);
        after.put("view_id", viewId);
        after.put("depth", depth);
        auditTrail.record("COLLECTION_RULE_ADD", "COLLECTION", collectionId, null, after,
                AuditTrail.diff("rule_id", ruleId, "rule_type", ruleType,
                        "collection_version", snapshot.collectionVersion()));

        return new CollectionDtos.RuleResult(collectionId, ruleId, snapshot.collectionVersion(),
                snapshot.memberCount(), snapshot.snapshotStatus());
    }

    /**
     * 展开接口：<b>必须按请求主体的隔离单元过滤后返回</b>，并给出 {@code filtered_out_count}。
     *
     * <p>id 集只在列表侧出现（D8）；空结果必须显式标 {@code empty=true}，
     * 否则 SDK 侧很容易把「空展开」当成「不过滤」——那正是 v1.1 {@code ALL} 的老病。</p>
     */
    @Transactional(readOnly = true)
    public CollectionDtos.MemberPage expandMembers(String collectionId, Integer version,
                                                   String partyId, String assignmentId,
                                                   String viewId, Instant asOf, Instant asKnownAt) {
        String tenantId = TenantContext.require();
        CollectionRow collection = requireCollection(tenantId, collectionId);
        int resolvedVersion = version == null ? collection.getCurrentVersion() : version;
        if (resolvedVersion <= 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "集合尚未物化（current_version=0），没有可展开的成员版本");
        }
        String subjectParty = trimToNull(partyId);
        if (subjectParty == null) {
            // 未显式传 party_id 时回落到令牌主体（管理端/本地登录）；服务级 API Key 没有
            // 主体，必须显式声明——绝不按"无主体=不过滤"处理（那是 fail-open）。
            String tokenParty = ActorContext.current();
            if (tokenParty != null && !tokenParty.isBlank()
                    && !ActorContext.ANONYMOUS.equals(tokenParty)) {
                subjectParty = tokenParty;
            }
        }
        if (subjectParty == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "展开必须带主体上下文：party_id 不能为空");
        }
        final String resolvedParty = subjectParty;

        Instant now = clock.now();
        Instant effectiveAsOf = asOf == null ? now : asOf;
        Instant effectiveAsKnownAt = asKnownAt == null ? now : asKnownAt;
        CheckDtos.Request subjectRequest = new CheckDtos.Request(tenantId,
                new CheckDtos.Subject(resolvedParty, trimToNull(assignmentId)), null,
                "collection:expand",
                new CheckDtos.Resource("COLLECTION", collectionId, Map.of()),
                new CheckDtos.Context(effectiveAsOf, effectiveAsKnownAt, null));
        SessionResolutionService.ResolvedSubject subject = sessionResolution.resolveSubject(
                tenantId, subjectRequest, effectiveAsOf, effectiveAsKnownAt);

        int total = mapper.countSnapshotMembers(tenantId, collectionId, resolvedVersion);
        IsolationUnitRow unit = isolationMapper.selectCurrentIsolationUnit(tenantId, subject.orgUnitId());
        if (unit == null) {
            // 主体无隔离单元：fail-closed——返回空集并把全部成员计为过滤掉（可解释，不是静默收窄）
            return new CollectionDtos.MemberPage(collectionId, resolvedVersion, total, 0, total,
                    List.of(), true, null, trimToNull(viewId), "ISOLATION_UNRESOLVED");
        }

        List<String> ids = mapper.selectSnapshotOrgUnitIds(tenantId, collectionId, resolvedVersion,
                List.of(unit.getIsolationUnitId()), trimToNull(viewId), effectiveAsOf, effectiveAsKnownAt);
        if (ids == null) {
            ids = List.of();
        }
        int filtered = Math.max(total - ids.size(), 0);
        String reason = ids.isEmpty() ? (total == 0 ? "COLLECTION_EMPTY" : "COLLECTION_EMPTY_AFTER_ISOLATION")
                : "OK";
        return new CollectionDtos.MemberPage(collectionId, resolvedVersion, total, ids.size(), filtered,
                List.copyOf(ids), ids.isEmpty(), unit.getIsolationUnitId(), trimToNull(viewId), reason);
    }

    private CollectionRow requireCollection(String tenantId, String collectionId) {
        String id = trimToNull(collectionId);
        if (id == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "collection_id 不能为空");
        }
        CollectionRow row = mapper.selectCollection(tenantId, id);
        if (row == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "集合不存在：" + id);
        }
        return row;
    }

    private void publishChanged(String collectionId, String changeKind,
                                CollectionMaterializationService.Result snapshot) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("collection_id", collectionId);
        payload.put("change_kind", changeKind);
        payload.put("collection_version", snapshot.collectionVersion());
        outboxWriter.publish(collectionId, "COLLECTION_CHANGED", snapshot.collectionVersion(), payload);
    }

    private void publishSnapshot(String collectionId, CollectionMaterializationService.Result snapshot) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("collection_id", collectionId);
        payload.put("collection_version", snapshot.collectionVersion());
        payload.put("member_count", snapshot.memberCount());
        // 表没有状态列：DEGRADED 随事件与接口结果携带，回溯按版本 + 事件对账
        payload.put("snapshot_status", snapshot.snapshotStatus());
        payload.put("degraded_rule_ids", snapshot.degradedRuleIds());
        outboxWriter.publish(collectionId, "COLLECTION_SNAPSHOT", snapshot.collectionVersion(), payload);
    }

    private static CollectionDtos.CollectionView toView(CollectionRow row) {
        return new CollectionDtos.CollectionView(row.getCollectionId(), row.getCollectionCode(),
                row.getCollectionName(), row.getCurrentVersion(), row.getMemberCount(), row.isActive());
    }

    private static List<String> normalizeOrgIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(raw.size());
        for (String value : raw) {
            String id = trimToNull(value);
            if (id == null) {
                throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "org_unit_id 不能为空");
            }
            if (!result.contains(id)) {
                result.add(id);
            }
        }
        return result;
    }

    private static String requireCode(String raw) {
        String code = trimToNull(raw);
        if (code == null || code.length() > MAX_CODE_LENGTH
                || !COLLECTION_CODE_PATTERN.matcher(code).matches()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "collection_code 必须匹配 " + COLLECTION_CODE_PATTERN.pattern()
                            + " 且长度不超过 " + MAX_CODE_LENGTH + "：" + raw);
        }
        return code;
    }

    private static String requireName(String raw) {
        String name = trimToNull(raw);
        if (name == null || name.length() > MAX_NAME_LENGTH) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "collection_name 不能为空且长度不超过 " + MAX_NAME_LENGTH);
        }
        return name;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
