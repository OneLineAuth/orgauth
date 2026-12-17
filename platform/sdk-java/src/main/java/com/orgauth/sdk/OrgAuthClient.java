package com.orgauth.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * OrgAuth鉴权引擎的接入客户端。
 *
 * <p><b>三条硬规则</b>（对应交付包与冻结包的要求）：</p>
 * <ol>
 *   <li><b>超时即降级</b>：中心超过 {@code timeout}（默认 200ms）无响应，转读本地快照。</li>
 *   <li><b>降级期 Fail-closed</b>：快照里查不到 → DENY，绝不"查不到就放行"。</li>
 *   <li><b>不让慢中心拖死业务</b>：连续失败达阈值后熔断一段时间，直接走快照，
 *       避免每次请求都白等一个超时。</li>
 * </ol>
 *
 * <p><b>业务方必须做的三件事</b>：
 * ① 检查 {@link CheckResult#isDegraded()} 并给出相应提示/告警；
 * ② 用 {@link RowFilterExpander} 展开 {@code UNDER} 等本地可展开的 row_filters，不要自己解析；
 * ③ 遇到 {@code op=COLLECTION} 不要交给展开器，改调
 * {@link #collectionMembers(String, Subject)}，并按返回的空集/{@code degraded} 落地。</p>
 *
 * <p>本类不依赖 Spring，可直接在任意 Java 服务里 new 出来用。</p>
 */
public final class OrgAuthClient {

    private static final Logger log = LoggerFactory.getLogger(OrgAuthClient.class);

    /** 连续失败多少次后熔断。3 次足够避开抖动，又不至于让中心恢复后迟迟不试探。 */
    private static final int FAILURE_THRESHOLD = 3;
    /** 熔断持续时长：期间直接读快照，不再打中心。 */
    private static final long CIRCUIT_OPEN_MILLIS = 30_000L;

    private static final String TENANT_HEADER = "X-Tenant-Id";

    private final String baseUrl;
    private final String endpoint;
    private final String tenantId;
    private final String apiKey;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicReference<PolicySnapshot> snapshot = new AtomicReference<>(PolicySnapshot.empty());

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile long circuitOpenUntil = 0L;

    public OrgAuthClient(String baseUrl, String tenantId) {
        this(baseUrl, tenantId, Duration.ofMillis(200));
    }

    public OrgAuthClient(String baseUrl, String tenantId, Duration timeout) {
        this(baseUrl, tenantId, timeout, "");
    }

    /** apiKey 用于外部调用方（CheckApiKeyFilter）；管理端可传空串。 */
    public OrgAuthClient(String baseUrl, String tenantId, Duration timeout, String apiKey) {
        this.baseUrl = stripTrailingSlash(baseUrl);
        this.endpoint = this.baseUrl + "/api/v1/check";
        this.tenantId = tenantId;
        this.timeout = timeout;
        this.apiKey = apiKey == null ? "" : apiKey;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** 更新本地快照（由周期对账任务调用；对账是 Pub/Sub 丢消息时的唯一兜底）。 */
    public void updateSnapshot(PolicySnapshot newSnapshot) {
        snapshot.set(newSnapshot);
        log.info("OrgAuth SDK 快照已更新，policyVersion={}", newSnapshot.getPolicyVersion());
    }

    public String currentSnapshotVersion() {
        return snapshot.get().getPolicyVersion();
    }

    /**
     * 判定某主体能否对某资源执行某动作（契约 v2.0 唯一入口）。
     *
     * <p><b>为什么只保留这一个入口</b>：v1 的 {@code check(partyId, ...)} 把身份简化成"人"，
     * 多任职时等价于取授权并集，会在运行时静默放大权限。v2.0 直接删掉旧签名，
     * 让所有调用方<b>编译期</b>失败并显式迁移到 {@link Subject}（人 + 任职）+
     * {@link CheckContext}（时点 + 维度），而不是在运行时给出一个看起来正常的错误结论。</p>
     *
     * <p>请求体 wire 名一律 snake_case：{@code subject.party_id} /
     * {@code subject.acting_assignment_id} / {@code context.as_of} /
     * {@code context.as_known_at} / {@code context.dimension}。</p>
     *
     * @param subject  判定主体；非空
     * @param action   {@code <resource_code>:<action>}，如 {@code order:delete}
     * @param resource 资源引用；{@code contextAttributes} 必含 {@code org_id}
     * @param context  时点 + 维度；可传 {@link CheckContext#empty()}，不可为 null（显式比省略安全）
     */
    public CheckResult check(Subject subject, String action, ResourceRef resource, CheckContext context) {
        Objects.requireNonNull(subject, "subject 不能为空（v2 入口要求显式身份）");
        Objects.requireNonNull(action, "action 不能为空");
        Objects.requireNonNull(resource, "resource 不能为空");
        Objects.requireNonNull(context, "context 不能为空；无时点/维度请传 CheckContext.empty()");

        if (System.currentTimeMillis() < circuitOpenUntil) {
            return fromSnapshot(subject, action, "CIRCUIT_OPEN");
        }

        try {
            Map<String, Object> body = checkBody(subject, action, resource, context);

            HttpRequest request = requestBuilder(endpoint)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                // 4xx = 请求/身份缺陷（含 TS-AUTH-1002、TS-AUTHZ-1001，以及未知字段 400 TS-COM-9001），
                // 不是"中心不可用"，绝不能读本地快照降级放行；5xx/超时才走快照熔断。
                if (response.statusCode() >= 400 && response.statusCode() < 500) {
                    return requestRejected(response.statusCode(), response.body());
                }
                throw new IllegalStateException("中心返回 HTTP " + response.statusCode());
            }

            CheckResult result = parse(response.body()).withDegraded(false);
            consecutiveFailures.set(0);
            return result;
        } catch (Exception e) {
            // 超时 / 连接失败 / 5xx / 报文异常，一律走降级路径
            int failures = consecutiveFailures.incrementAndGet();
            if (failures >= FAILURE_THRESHOLD && System.currentTimeMillis() >= circuitOpenUntil) {
                circuitOpenUntil = System.currentTimeMillis() + CIRCUIT_OPEN_MILLIS;
                log.warn("OrgAuth SDK 连续失败 {} 次，熔断 {}ms，期间只读本地快照", failures, CIRCUIT_OPEN_MILLIS);
            }
            log.warn("OrgAuth /check 调用失败，降级到本地快照：{}", e.toString());
            return fromSnapshot(subject, action, "DEGRADED: " + e.getMessage());
        }
    }

    /**
     * 构造契约 v2.0 请求体。抽出成独立方法，是为了让"wire 名是否正确"能被测试直接盯住，
     * 而不是只能靠端到端联调发现。
     */
    private Map<String, Object> checkBody(Subject subject, String action, ResourceRef resource,
                                          CheckContext context) {
        Map<String, Object> subjectNode = new LinkedHashMap<>();
        subjectNode.put("party_id", subject.partyId());
        if (subject.actingAssignmentId() != null) {
            subjectNode.put("acting_assignment_id", subject.actingAssignmentId());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("subject", subjectNode);
        body.put("action", action);
        body.put("resource", Map.of(
                "type", resource.type(),
                "id", resource.id(),
                "context_attributes", resource.contextAttributes()));

        Map<String, Object> contextNode = new LinkedHashMap<>();
        if (context.asOf() != null) {
            contextNode.put("as_of", context.asOf().toString());
        }
        if (context.asKnownAt() != null) {
            contextNode.put("as_known_at", context.asKnownAt().toString());
        }
        if (context.dimension() != null) {
            contextNode.put("dimension", context.dimension());
        }
        if (!contextNode.isEmpty()) {
            body.put("context", contextNode);
        }
        return body;
    }

    /**
     * 批量判定。单条失败不拖垮整批；整批 HTTP 失败时按快照 fail-closed。
     */
    public List<CheckResult> checkBatch(List<CheckItem> items) {
        if (items == null || items.isEmpty()) return List.of();
        try {
            List<Map<String, Object>> requests = new ArrayList<>();
            for (CheckItem item : items) {
                requests.add(checkBody(item.subject(), item.action(), item.resource(), item.context()));
            }
            Map<String, Object> payload = Map.of("requests", requests);
            HttpRequest request = requestBuilder(endpoint + "/batch")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                // 4xx 是请求/身份缺陷：整批 fail-closed，不得逐条读快照放行。
                if (response.statusCode() >= 400 && response.statusCode() < 500) {
                    int status = response.statusCode();
                    return items.stream().map(i -> requestRejected(status, response.body())).toList();
                }
                throw new IllegalStateException("中心返回 HTTP " + response.statusCode());
            }
            JsonNode root = objectMapper.readTree(response.body()).path("data").path("items");
            List<CheckResult> results = new ArrayList<>();
            for (JsonNode item : root) {
                JsonNode result = item.path("result");
                if (result.isMissingNode() || result.isNull()) {
                    results.add(CheckResult.deny("BATCH_ERROR: " + item.path("error").asText("unknown")));
                } else {
                    results.add(parseResult(result).withDegraded(false));
                }
            }
            consecutiveFailures.set(0);
            return results;
        } catch (Exception e) {
            log.warn("OrgAuth /check/batch 调用失败，逐条降级到本地快照：{}", e.toString());
            return items.stream()
                    .map(i -> fromSnapshot(i.subject(), i.action(), "DEGRADED: " + e.getMessage()))
                    .toList();
        }
    }

    /**
     * 可见组织 ID 列表。失败时返回空列表（fail-closed），reason 标记 DEGRADED。
     */
    public VisibleOrgsResult visibleOrgs(String partyId, String action, String viewCode) {
        String view = viewCode == null || viewCode.isBlank() ? "ADMIN" : viewCode;
        try {
            String query = "?party_id=" + enc(partyId) + "&action=" + enc(action) + "&view_code=" + enc(view);
            HttpRequest request = requestBuilder(baseUrl + "/api/v1/visible-orgs" + query)
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("中心返回 HTTP " + response.statusCode());
            }
            JsonNode data = objectMapper.readTree(response.body()).path("data");
            List<String> ids = new ArrayList<>();
            for (JsonNode id : data.path("org_unit_ids")) ids.add(id.asText());
            return new VisibleOrgsResult(data.path("view_code").asText(view), ids,
                    data.path("count").asInt(ids.size()), data.path("reason").asText(""));
        } catch (Exception e) {
            log.warn("OrgAuth /visible-orgs 调用失败，按 fail-closed 返回空：{}", e.toString());
            return new VisibleOrgsResult(view, List.of(), 0, "DEGRADED: " + e.getMessage());
        }
    }

    /**
     * 展开集合型授权对象（ADR-016 D6）：{@code GET /api/v1/collections/{id}/members?version=&party_id=}。
     *
     * <p><b>为什么不复用 {@link RowFilterExpander}</b>：{@code COLLECTION} 的语义不是
     * "把 <id>@<version> 换成成员列表"这么简单——服务端必须按<b>请求主体</b>的可见单元过滤，
     * 并把 {@code filtered_out_count} 一起带回来。这个调用需要主体上下文和网络，不能放在
     * 纯本地展开器里；更重要是它<b>绝不</b>生成 {@code IN(...)}。</p>
     *
     * <p><b>失败语义（fail-closed）</b>：网络异常 / 404 / 权限失败一律返回<b>空集</b>
     * （{@code empty=true}、{@code orgUnitIds=[]}），并置 {@code degraded=true} + {@code reason}。
     * 空集是"范围内没有成员"，绝不是"不过滤"；把失败当 no-op 就是整表放行。</p>
     *
     * @param collectionRef {@code "<collection_id>@<version>"}，版本必须显式（ADR-016 §6）
     * @param subject       展开必须带主体；用谁的身份看决定哪些成员可见
     * @throws IllegalArgumentException ref 格式非法（缺 {@code @version}）—— 这是调用方缺陷，
     *         不是中心不可用，不能静默吞掉
     */
    public CollectionMembersResult collectionMembers(String collectionRef, Subject subject) {
        Objects.requireNonNull(collectionRef, "collectionRef 不能为空（格式 <collection_id>@<version>）");
        Objects.requireNonNull(subject, "subject 不能为空：无主体的展开等于跨单元泄露");
        int at = collectionRef.lastIndexOf('@');
        if (at <= 0 || at == collectionRef.length() - 1) {
            throw new IllegalArgumentException(
                    "collectionRef 必须为 <collection_id>@<version>，实际为：" + collectionRef);
        }
        String collectionId = collectionRef.substring(0, at);
        int version;
        try {
            version = Integer.parseInt(collectionRef.substring(at + 1));
            if (version < 0) throw new NumberFormatException("negative");
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "collectionRef 的版本必须是非负整数（形如 COL-1@3），实际为：" + collectionRef);
        }

        try {
            StringBuilder query = new StringBuilder()
                    .append("?version=").append(version)
                    .append("&party_id=").append(enc(subject.partyId()));
            if (subject.hasActingAssignment()) {
                query.append("&assignment_id=").append(enc(subject.actingAssignmentId()));
            }
            HttpRequest request = requestBuilder(
                    baseUrl + "/api/v1/collections/" + enc(collectionId) + "/members" + query)
                    .GET().build();
            HttpResponse<String> response = http.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("中心返回 HTTP " + response.statusCode());
            }
            JsonNode data = objectMapper.readTree(response.body()).path("data");
            List<String> ids = new ArrayList<>();
            for (JsonNode id : data.path("org_unit_ids")) {
                ids.add(id.asText());
            }
            String reason = textOrNull(data, "reason");
            Integer responseVersion = intOrNull(data, "collection_version");
            String responseId = textOrNull(data, "collection_id");
            return new CollectionMembersResult(
                    responseId == null ? collectionId : responseId,
                    responseVersion == null ? version : responseVersion,
                    intOrNull(data, "member_count"),
                    intOrNull(data, "visible_count"),
                    intOrNull(data, "filtered_out_count"),
                    ids,
                    data.path("empty").asBoolean(ids.isEmpty()),
                    false,
                    reason == null ? "" : reason);
        } catch (Exception e) {
            log.warn("OrgAuth集合成员展开失败，按空集 fail-closed：collection={}@{}，{}",
                    collectionId, version, e.toString());
            return CollectionMembersResult.degraded(collectionId, version, "DEGRADED: " + e.getMessage());
        }
    }

    /**
     * 直接展开一个 {@code op=COLLECTION} 的 row filter；其它 op 一律拒绝。
     *
     * @throws IllegalArgumentException 不是 COLLECTION —— 避免调用方拿 EQ/IN 误用这个接口
     */
    public CollectionMembersResult collectionMembers(CheckResult.RowFilter filter, Subject subject) {
        Objects.requireNonNull(filter, "filter 不能为空");
        if (RowFilterOp.fromWire(filter.op()) != RowFilterOp.COLLECTION) {
            throw new IllegalArgumentException("只接受 op=COLLECTION 的 row filter，实际 op=" + filter.op());
        }
        return collectionMembers(filter.value(), subject);
    }

    /**
     * 集合成员展开结果。
     *
     * <p>{@code empty} 是给下游的硬信号：<b>空集 ≠ 不过滤</b>。展开失败时同样
     * {@code empty=true} 且 {@code degraded=true}，调用方必须把 {@code orgUnitIds}
     * 当"范围内为空"落地（如 {@code IN ()} / 0 行），而不是跳过过滤。</p>
     *
     * @param filteredOutCount 被隔离闸门/视图过滤掉的成员数（R1 可解释性字段）；
     *                         失败时为 {@code null}（未知，不是 0）
     * @param degraded         是否因失败而按空集处理
     */
    public record CollectionMembersResult(
            String collectionId, int collectionVersion,
            Integer memberCount, Integer visibleCount, Integer filteredOutCount,
            List<String> orgUnitIds, boolean empty, boolean degraded, String reason) {

        public CollectionMembersResult {
            orgUnitIds = orgUnitIds == null ? List.of() : List.copyOf(orgUnitIds);
            reason = reason == null ? "" : reason;
        }

        static CollectionMembersResult degraded(String collectionId, int version, String reason) {
            return new CollectionMembersResult(collectionId, version,
                    null, null, null, List.of(), true, true, reason);
        }

        /** {@code true} 表示"范围内为空"；下游必须按空集落地，绝不能跳过过滤。 */
        public boolean isEmptySet() {
            return empty || orgUnitIds.isEmpty();
        }
    }

    /**
     * 拉取组织边快照，供 SDK 本地展开 UNDER 使用。
     * 失败时返回空快照，由业务方按 fail-closed 处理。
     */
    public OrgSnapshot loadOrgSnapshot(String viewCode) {
        String view = viewCode == null || viewCode.isBlank() ? "ADMIN" : viewCode;
        try {
            HttpRequest request = requestBuilder(baseUrl + "/api/v1/org-snapshot?view_code=" + enc(view))
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("中心返回 HTTP " + response.statusCode());
            }
            JsonNode edges = objectMapper.readTree(response.body()).path("data").path("edges");
            OrgSnapshot.Builder builder = OrgSnapshot.builder(view);
            for (JsonNode edge : edges) {
                String id = edge.path("org_unit_id").asText(null);
                if (id == null || id.isBlank()) continue;
                String parent = edge.path("parent_id").isNull() ? null : edge.path("parent_id").asText(null);
                builder.node(id, parent);
            }
            return builder.build();
        } catch (Exception e) {
            log.warn("OrgAuth /org-snapshot 拉取失败，返回空组织快照：{}", e.toString());
            return OrgSnapshot.builder(view).build();
        }
    }

    /**
     * 客户系统嵌入用：返回“我的组织/角色/权限/可见范围”。
     * 普通员工不登录OrgAuth；客户系统用自己的登录态确认 partyId 后调用。
     * 失败返回空权限上下文（fail-closed）。
     */
    public MyContextResult myContext(String partyId, String action, String viewCode) {
        String view = viewCode == null || viewCode.isBlank() ? "ADMIN" : viewCode;
        try {
            String query = "/api/v1/my-context?party_id=" + enc(partyId)
                    + "&action=" + enc(action == null ? "org:read" : action)
                    + "&view_code=" + enc(view);
            HttpRequest request = requestBuilder(baseUrl + query).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("中心返回 HTTP " + response.statusCode());
            }
            JsonNode data = objectMapper.readTree(response.body()).path("data");
            List<String> roles = new ArrayList<>();
            for (JsonNode r : data.path("role_codes")) roles.add(r.asText());
            List<String> perms = new ArrayList<>();
            for (JsonNode p : data.path("permissions")) perms.add(p.asText());
            List<String> orgs = new ArrayList<>();
            for (JsonNode o : data.path("visible_org_ids")) orgs.add(o.asText());
            return new MyContextResult(
                    data.path("party_id").asText(partyId),
                    data.path("party_name").asText(null),
                    data.path("tenant_id").asText(tenantId),
                    roles, perms, data.path("view_code").asText(view), orgs,
                    data.path("visible_org_count").asInt(orgs.size()),
                    data.path("scope_reason").asText(""),
                    extractPolicyVersion(data));
        } catch (Exception e) {
            log.warn("OrgAuth /my-context 调用失败，按 fail-closed 返回空上下文：{}", e.toString());
            return new MyContextResult(partyId, null, tenantId, List.of(), List.of(), view,
                    List.of(), 0, "DEGRADED: " + e.getMessage(), null);
        }
    }

    public record MyContextResult(
            String partyId, String partyName, String tenantId,
            List<String> roleCodes, List<String> permissions, String viewCode,
            List<String> visibleOrgIds, int visibleOrgCount, String scopeReason,
            String policyVersion) {
    }

    private HttpRequest.Builder requestBuilder(String uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(uri))
                .timeout(timeout)
                .header("Content-Type", "application/json; charset=utf-8")
                .header(TENANT_HEADER, tenantId);
        if (!apiKey.isBlank()) builder.header("X-API-Key", apiKey);
        return builder;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /**
     * 批量判定的一项（契约 v2.0 形态）。
     *
     * <p>旧的 {@code CheckItem(partyId, action, resourceType, resourceId, attrs)} 已删除：
     * 批量入口同样不能退化成"只按人"的身份模型，否则单条 {@code check} 迁移了、
     * 批量仍是并集语义，破坏面只是变小而没有消失。</p>
     */
    public record CheckItem(Subject subject, String action, ResourceRef resource, CheckContext context) {

        public CheckItem {
            Objects.requireNonNull(subject, "subject 不能为空");
            Objects.requireNonNull(action, "action 不能为空");
            Objects.requireNonNull(resource, "resource 不能为空");
            Objects.requireNonNull(context, "context 不能为空；无时点/维度请传 CheckContext.empty()");
        }
    }

    public record VisibleOrgsResult(String viewCode, List<String> orgUnitIds, int count, String reason) {
    }

    /**
     * 降级判定：快照里有明确授权才 ALLOW，否则 DENY。
     *
     * <p>这是"Fail-closed"的落地点：不知道 ≠ 允许。</p>
     */
    private CheckResult fromSnapshot(Subject subject, String action, String why) {
        PolicySnapshot current = snapshot.get();
        return current.find(subject.partyId(), action)
                .map(filters -> new CheckResult(true, filters, why + " (snapshot v" + current.getPolicyVersion() + ")",
                        current.getPolicyVersion(), true))
                .orElseGet(() -> new CheckResult(false, List.of(),
                        why + "：快照无该授权，Fail-closed", current.getPolicyVersion(), true));
    }

    /**
     * 中心明确拒绝（4xx）时的 fail-closed 结果：<b>不读本地快照</b>，直接 DENY。
     *
     * <p>4xx 表示请求/身份/租户本身有问题（如 403 {@code TS-AUTH-1002}、400 {@code TS-AUTHZ-1001}，
     * 或字段拼错触发的 400 {@code TS-COM-9001}），不是"中心暂时不可用"。若仍走快照降级，
     * 快照里若恰好有该授权就会把一次明确拒绝变成 ALLOW，属于 fail-open。
     * 这里用 {@code degraded=false} 表明中心有响应，只是拒绝了请求。</p>
     *
     * <p><b>为什么把中心 message 带进 reason：</b>字段拼错（如把 {@code context.as_of}
     * 写成 {@code context.asOf}）现在会被中心 400 拒绝，message 里指名未知字段与可用字段。
     * 只回 {@code HTTP_400} 会让调用方以为"鉴权失败"而忽略"请求体写错了"，排障方向跑偏。
     * message 来自请求自身的校验结果，不泄露服务端内部信息；解析失败时退回通用文案。</p>
     */
    private CheckResult requestRejected(int statusCode, String responseBody) {
        String detail = "";
        try {
            detail = objectMapper.readTree(responseBody).path("message").asText("");
        } catch (Exception ignored) {
            // 非 JSON / 空 body：不影响 fail-closed 结论，用通用文案
        }
        String reason = "HTTP_" + statusCode + ": "
                + (detail.isBlank() ? "中心拒绝请求" : detail)
                + "（Fail-closed，不降级放行）";
        return new CheckResult(false, List.of(), reason, null, false, false);
    }

    private CheckResult parse(String responseBody) throws Exception {
        JsonNode root = objectMapper.readTree(responseBody);
        return parseResult(root.path("data"));
    }

    private CheckResult parseResult(JsonNode data) {
        boolean allowed = "ALLOW".equals(data.path("decision").asText());

        List<CheckResult.RowFilter> filters = new ArrayList<>();
        for (JsonNode node : data.path("row_filters")) {
            filters.add(new CheckResult.RowFilter(
                    node.path("field").asText(null),
                    node.path("op").asText(null),
                    node.path("value").isNull() ? null : node.path("value").asText(null)));
        }
        return new CheckResult(allowed, filters, data.path("reason").asText(null),
                extractPolicyVersion(data),
                data.path("policy_version_exact").asBoolean(false), false,
                textOrNull(data, "decision_path"),
                parseSubjectContext(data.path("subject_context")),
                textOrNull(data, "dimension"),
                parseCollectionScope(data.path("collection_scope")),
                parseFieldPolicy(data.path("field_policy")));
    }

    /**
     * 解析 {@code field_policy{mode,fields[],uncovered}}（契约 v1.3 S3）。
     *
     * <p><b>缺字段 = 最严</b>：老中心不返回 {@code field_policy} 时用
     * {@link FieldPolicy#strict()}，不能因为对方版本旧就假定"全部可见"。</p>
     *
     * <p><b>未知 mode / 未知 access 一律收紧</b>：未知 mode → 整个策略 strict；
     * 未知 access → 该条按 {@code HIDDEN}；{@code uncovered} 非 HIDDEN 也强制 HIDDEN。
     * 永远不把无法识别的值解释成更宽的访问级别。</p>
     */
    private static FieldPolicy parseFieldPolicy(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isObject()) {
            return FieldPolicy.strict();
        }
        String mode = textOrNull(node, "mode");
        if (!FieldPolicy.MODE_EXPLICIT.equals(mode)) {
            return FieldPolicy.strict();
        }
        List<FieldPolicyEntry> fields = new ArrayList<>();
        for (JsonNode item : node.path("fields")) {
            if (item == null || !item.isObject()) continue;
            String field = textOrNull(item, "field");
            if (field == null || field.isBlank()) continue;
            fields.add(new FieldPolicyEntry(field, FieldAccess.fromWire(textOrNull(item, "access"))));
        }
        // uncovered 只可能是 HIDDEN：中心若回了更宽的值，SDK 不跟随——字段默认必须最严。
        return new FieldPolicy(FieldPolicy.MODE_EXPLICIT, fields, FieldAccess.HIDDEN);
    }

    /**
     * 解析 {@code collection_scope{reported_count, visible_count, filtered_out_count, collections[]}}
     * （契约 v2.2 / ADR-016 §5）。
     *
     * <p>整个对象缺失 → {@code null}；对象在但某个计数缺失 → 该计数保留 {@code null}。
     * <b>不补 0</b>：0 是"确实没有"，缺字段是"中心没给"，两者在排障和审计里含义相反。</p>
     */
    private static CollectionScope parseCollectionScope(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isObject()) {
            return null;
        }
        List<CollectionRef> collections = new ArrayList<>();
        for (JsonNode item : node.path("collections")) {
            if (item == null || !item.isObject()) continue;
            collections.add(new CollectionRef(
                    textOrNull(item, "collection_id"),
                    intOrNull(item, "collection_version"),
                    intOrNull(item, "reported_count"),
                    intOrNull(item, "visible_count"),
                    intOrNull(item, "filtered_out_count")));
        }
        return new CollectionScope(
                intOrNull(node, "reported_count"),
                intOrNull(node, "visible_count"),
                intOrNull(node, "filtered_out_count"),
                collections);
    }

    private static Integer intOrNull(JsonNode data, String field) {
        JsonNode node = data.path(field);
        if (node.isMissingNode() || node.isNull() || !node.isNumber()) return null;
        return node.asInt();
    }

    /**
     * 解析 {@code subject_context{assignment_id, legal_entity_id, org_unit_id}}。
     *
     * <p>老中心没有该对象时返回 null（"举证缺失"），不构造空对象冒充"已解析"。
     * {@code legal_entity_id} / {@code org_unit_id} 允许为 null：前者未采集、后者取决于任职形态。</p>
     */
    private static SubjectContext parseSubjectContext(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isObject()) {
            return null;
        }
        String assignmentId = textOrNull(node, "assignment_id");
        if (assignmentId == null) {
            return null;
        }
        return new SubjectContext(assignmentId,
                textOrNull(node, "legal_entity_id"),
                textOrNull(node, "org_unit_id"));
    }

    /**
     * 取快照对账用的策略版本（S5 决议）。
     *
     * <p>优先 {@code current_policy_version}（"当前最新"）；老中心没有该字段时回退到
     * {@code policy_version}（"判定所依据的值"）——过渡期双读，避免少一个字段就把
     * SDK 的对账链路打断。两者都取不到时返回 null，由调用方按"版本未知"处理。</p>
     */
    private static String extractPolicyVersion(JsonNode data) {
        String current = textOrNull(data, "current_policy_version");
        return current != null ? current : textOrNull(data, "policy_version");
    }

    private static String textOrNull(JsonNode data, String field) {
        JsonNode node = data.path(field);
        if (node.isMissingNode() || node.isNull()) return null;
        String text = node.asText(null);
        return text == null || text.isBlank() ? null : text;
    }

    private static String stripTrailingSlash(String baseUrl) {
        return baseUrl != null && baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}
