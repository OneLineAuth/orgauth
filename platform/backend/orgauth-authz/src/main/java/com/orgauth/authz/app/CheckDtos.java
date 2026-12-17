package com.orgauth.authz.app;

import com.orgauth.authz.domain.FieldAccess;

import java.time.Instant;
import java.util.List;

/**
 * {@code /check} 的请求/响应模型（契约 v2.0 §1/§5，旧版 v1.0 §7 作为过渡兼容）。
 *
 * <p>放在 app 层而不是 contract 模块：目前只有 authz 自己用；
 * 等 SDK 开始依赖时再下沉到 contract，避免过早把内部结构变成跨服务契约。</p>
 *
 * <p><b>wire 名一律 snake_case</b>：服务全局 {@code spring.jackson.property-naming-strategy=SNAKE_CASE}，
 * 因此 {@code partyId → party_id}、{@code actingAssignmentId → acting_assignment_id}、
 * {@code subjectContext → subject_context} 自动成立，<b>不要</b>改成 camelCase，
 * 也不要加 {@code @JsonProperty} 逐个手写——两种写法混用必然漂移。</p>
 */
public final class CheckDtos {

    private CheckDtos() {
    }

    /**
     * 判定请求（契约 v2.0 §1）。
     *
     * <p>{@code subject} 是新契约的身份入口；{@code principal} 是 v1 过渡字段。
     * 两者并存时按契约 §6-M2 直接拒绝（1001），不做"优先取 subject"的隐式选择——
     * 隐式选择会让调用方在过渡期产生两套行为，出问题时无法判断用的是哪一个。
     *
     * <p>{@code tenantId} 只允许由令牌解析；body 出现且不一致 → 403。保留该字段仅为旧调用方兼容。
     */
    public record Request(
            String tenantId,
            Subject subject,
            Principal principal,
            String action,
            Resource resource,
            Context context
    ) {

        /** v1 兼容构造器：只有 principal、没有 subject。 */
        public Request(String tenantId, Principal principal, String action,
                       Resource resource, Context context) {
            this(tenantId, null, principal, action, resource, context);
        }
    }

    /**
     * 判定主体（人 + 可选的任职会话）。
     *
     * <p>{@code actingAssignmentId} 缺省时由服务按 {@code as_of/as_known_at} 解析唯一有效任职；
     * 0 条或 ≥2 条一律 400（1005），<b>绝不</b>回落主职或取并集。
     *
     * <p><b>{@code agentId} / {@code onBehalfOf} 是早期版本 的契约占位，本期不支持（Agent 能力 才做
     * Agent 主体与委托链）。</b>它们出现在 DTO 与
     * {@code CheckRequestGuard} 的白名单里，<b>只是为了让拒绝变得可解释</b>：
     * 不放进白名单的话，调用方会收到"未知字段 + 可用字段清单"（同样是 400），
     * 但看不出"这个字段是将来要支持的"，会误以为拼写错了、反复试。
     *
     * <p>因此它们在服务端是<b>显式拒绝</b>（400 + {@code data.reason=AGENT_SUBJECT_NOT_SUPPORTED}），
     * 不是静默忽略：静默忽略 = 调用方以为"以 Agent 身份判过了"，实际判的是 party 的权限，
     * 这在鉴权系统里是最坏的一种"看起来成功"。
     */
    public record Subject(String partyId, String actingAssignmentId,
                          /** Agent 能力：Agent 主体 ID。本期非空即 400（AGENT_SUBJECT_NOT_SUPPORTED）。 */
                          String agentId,
                          /** Agent 能力：委托代表哪个 party。本期非空即 400（AGENT_SUBJECT_NOT_SUPPORTED）。 */
                          String onBehalfOf) {

        /**
         * 兼容构造（早期版本 之前的全部调用点）：不含 Agent 占位字段。
         * 保留它让存量构造点与测试无需为新增字段改写。
         */
        public Subject(String partyId, String actingAssignmentId) {
            this(partyId, actingAssignmentId, null, null);
        }
    }

    /** v1 过渡字段（契约 §6-M1/M2）：仅在无 {@code subject} 时读取。 */
    public record Principal(String partyId) {
    }

    /**
     * 资源。{@code contextAttributes} 由业务方提供（OrgAuth不反查业务库）：
     * 至少要有 {@code org_id}，SELF 场景还要 {@code owner_party_id}。
     */
    public record Resource(String type, String id, java.util.Map<String, String> contextAttributes) {
    }

    /**
     * 时点 + 维度上下文（契约 v2.0 §1）。
     *
     * <p>{@code dimension} 是<b>授权口径</b>（单值字符串，非数组），不是架构视图 {@code view_code}；
     * 0/1/≥2 维规则见 {@code SessionResolutionService#resolveDimension}（T6）。
     */
    public record Context(Instant asOf, Instant asKnownAt, String dimension) {

        /** v1 兼容构造器：没有 dimension。 */
        public Context(Instant asOf, Instant asKnownAt) {
            this(asOf, asKnownAt, null);
        }
    }

    /**
     * 任职会话上下文（契约 v2.0 §5，200 恒有）。
     *
     * <p>它是"这次判定以哪个任职做的"的举证字段：没有它，调用方与审计都无法区分
     * "人没有权限"和"人用错了任职"。{@code legalEntityId} 取任职快照；
     * 历史行为 NULL 表示未采集（V24 回填前），不是"无限制"。
     */
    public record SubjectContext(String assignmentId, String legalEntityId, String orgUnitId,
                                 /**
                                  * ADR-019 / v1.6：会话任职的岗位ID（可空）。为空 = 该任职没有
                                  * 岗位授权来源；不继承组织、不继承上级岗位、不猜同名文本。
                                  */
                                 String positionId,
                                 /**
                                  * Agent 与委托：Agent 场景下"隔离闸门降级"标记。
                                  *
                                  * <p>Agent 没有任职/没有隔离单元时，闸门退化为"只校验委托人单元"——
                                  * 这是<b>放松</b>了一道边界，所以必须显式回带 {@code degraded=true}，
                                  * 让调用方与审计能看见"这次判定没有被完整双检"。</p>
                                  *
                                  * <p>非 Agent 请求恒为 {@code null}，并由 {@code @JsonInclude(NON_NULL)}
                                  * 保证<b>不出现在 JSON 里</b>——早期版本 的 wire 兼容性不能因为多一个
                                  * "只在特定场景出现"的字段而破功。</p>
                                  */
                                 @com.fasterxml.jackson.annotation.JsonInclude(
                                         com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                 Boolean degraded) {

        /** 兼容 v1.5 的三参构造（position_id 为空 = 无岗位来源）。 */
        public SubjectContext(String assignmentId, String legalEntityId, String orgUnitId) {
            this(assignmentId, legalEntityId, orgUnitId, null, null);
        }

        /** 兼容 v1.6 的四参构造（无 Agent 降级标记）。 */
        public SubjectContext(String assignmentId, String legalEntityId, String orgUnitId,
                              String positionId) {
            this(assignmentId, legalEntityId, orgUnitId, positionId, null);
        }
    }

    /**
     * 判定结果。
     *
     * <p>{@code decisionPath} 对齐契约 v1.1 §0.5/§0.6：只表示"输入有没有带时点参数"
     * （{@code FAST}/{@code TEMPORAL}），不表示耗时，也不按传入值是否等于 now 判断。
     * 内部 DENY 分支先以 {@code null} 占位，由 {@code check} 统一补齐
     * （包括 DENY 也要带 {@code subject_context} + {@code dimension}，契约 v2.0 §5）。</p>
     */
    public record Response(
            String decision,
            List<RowFilter> rowFilters,
            String reason,
            String policyVersion,
            /** 判定所依据的版本是否"当时那个版本"；本版本无版本历史表（契约 v1.1 TBD-1），恒为 false。 */
            boolean policyVersionExact,
            /** 当前最新策略版本：SDK / 前端做快照与缓存对账用（S5 决议）。 */
            String currentPolicyVersion,
            String decisionPath,
            /**
             * S4：显式 DENY（{@code explicit_deny_rule}）没有时间轴。当本次判定命中它且走
             * TEMPORAL 路径时为 true——这条拒绝依据不能按历史时点回放，回放结果可能与
             * 被拒当时的真实情况不符。其余情况为 false。
             */
            boolean denyNotTimeAware,
            /**
             * S7：TEMPORAL 判定里的 {@code UNDER} 是用"判定当时"的组织树展开的，不能用
             * 当前组织快照重新展开。当 {@code decision_path=TEMPORAL} 且 row_filters 含
             * {@code op=UNDER} 时为 false；FAST 路径（以及不含 UNDER 的 TEMPORAL）为 true。
             */
            boolean rowFilterExpandable,
            /** 契约 v2.0 §5：200（含 DENY）恒有，用于举证"以哪个任职判的"。 */
            SubjectContext subjectContext,
            /** 契约 v2.0 §5：实际生效维度（含 0 维租户回落 default），不是请求原值。 */
            String dimension,
            /**
             * 契约 v2.0 §5：本次实际读取的范围策略内容指纹（{@code sha256:...}）。
             * ALLOW 必填；DENY 为 null。它回答"这条 ALLOW 读的是哪几条策略"，
             * 是 SDK 快照与审计对账的依据。
             */
            String scopePolicyHash,
            /** 契约 v2.0 §5：填充后的业务时点（未传时为 now），不是请求原文。 */
            Instant asOf,
            /** 契约 v2.0 §5：填充后的认知时点（未传时为 now），不是请求原文。 */
            Instant asKnownAt,
            /**
             * ADR-016 §5 / R1：本次判定命中的集合范围计数（reported / visible / filtered_out_count）。
             * 未命中任何 COLLECTION 策略时为 null；命中时 DENY/ALLOW 都带，
             * 因为「过滤了多少」本身就是拒绝/放行的解释。
             */
            CollectionScope collectionScope,
            /**
             * v1.3 S3：字段策略。内核只回答"这个字段该不该给、该不该脱敏"，
             * <b>不返回脱敏后的数据</b>。DENY / 无规则时都是
             * {@code mode=EXPLICIT, fields=[], uncovered=HIDDEN}（最严全集），
             * 不用 null/空对象表示"无限制"。恒非 null。
             */
            FieldPolicy fieldPolicy,
            /**
             * ADR-019 / v1.6：本轮命中的授权来源集合，如 {@code ["ASSIGNMENT","POSITION"]}。
             * 用于回答"这条 ALLOW 是任职给的还是岗位给的"。DENY / 无来源时为 null。
             * 这是增量字段，旧 SDK 忽略未知字段即可。
             */
            List<String> grantSources,
            /**
             * 参数约束（契约 §5.1）：工具参数约束。**仅 Agent 场景出现**；普通请求为 null，
             * 由 {@code @JsonInclude(NON_NULL)} 保证键不出现在 JSON 里。
             *
             * <p><b>{@code []} 与"键不存在"不等价</b>：前者是"这次判定算过约束，结论是没有约束"，
             * 后者是"这个场景不产出约束"。Agent 场景的 DENY 也回 {@code []}
             * （不回显不可满足的原始约束，避免被当成可用范围；原始值在决策日志里）。</p>
             */
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<ParamConstraint> paramConstraints,
            /**
             * 审批闸门（契约 §5.2）：审批工单 ID。
             *
             * <p><b>只在 {@code decision=REQUIRE_APPROVAL} 时出现</b>；其它场景为 null，
             * 由 {@code @JsonInclude(NON_NULL)} 保证键不出现——早期版本 的键集不受影响。</p>
             *
             * <p>调用方拿到它**不得执行**本次动作：必须走审批，并在批准后<b>重新</b> `/check`。</p>
             */
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String approvalTicketId,
            /** 审批闸门：工单过期时间（ISO-8601）；过期后需重新 `/check`（不复用旧单）。 */
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Instant approvalExpiresAt,
            /**
             * 配额（契约 §5.4.4）：配额明细，**仅 Agent 分支**且有生效配额时出现。
             *
             * <p>校验按动作走、字段按分支走（§5.4.11）：普通请求超限时响应里没有本字段，
             * 但 `decision=DENY` 且 `reason` 是 `QUOTA_EXCEEDED`。</p>
             */
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Quota quota
    ) {

        /**
         * 配额响应体（契约 §5.4.4）。
         *
         * <p>做成对象而不是平铺 `remaining`：平铺意味着每加一个配额字段就多一个顶层键，
         * 而顶层键集在早期版本 已经锁过三次，不能再开口子。</p>
         */
        public record Quota(long remaining, boolean wouldExceed, long limit,
                            String windowKind, java.time.Instant windowEnd) {
        }

        /**
         * 兼容调用（v1.6 之前）：不含 {@code grant_sources}。
         * 保留它让存量构造点/测试无需为新增字段改写全部参数。
         */
        public Response(String decision, List<RowFilter> rowFilters, String reason, String policyVersion,
                        boolean policyVersionExact, String currentPolicyVersion, String decisionPath,
                        boolean denyNotTimeAware, boolean rowFilterExpandable,
                        SubjectContext subjectContext, String dimension,
                        String scopePolicyHash, Instant asOf, Instant asKnownAt,
                        CollectionScope collectionScope, FieldPolicy fieldPolicy) {
            this(decision, rowFilters, reason, policyVersion, policyVersionExact, currentPolicyVersion,
                    decisionPath, denyNotTimeAware, rowFilterExpandable, subjectContext, dimension,
                    scopePolicyHash, asOf, asKnownAt, collectionScope, fieldPolicy, null, null, null, null, null);
        }

        /**
         * 兼容调用（S3 之前）：不含 {@code field_policy}。
         *
         * <p>默认值必须是"最严全集"而不是"不限制"：老调用点/老测试没有能力声明字段，
         * 内核就不能替它们放行任何字段。</p>
         */
        public Response(String decision, List<RowFilter> rowFilters, String reason, String policyVersion,
                        boolean policyVersionExact, String currentPolicyVersion, String decisionPath,
                        boolean denyNotTimeAware, boolean rowFilterExpandable,
                        SubjectContext subjectContext, String dimension,
                        String scopePolicyHash, Instant asOf, Instant asKnownAt,
                        CollectionScope collectionScope) {
            this(decision, rowFilters, reason, policyVersion, policyVersionExact, currentPolicyVersion,
                    decisionPath, denyNotTimeAware, rowFilterExpandable, subjectContext, dimension,
                    scopePolicyHash, asOf, asKnownAt, collectionScope, FieldPolicy.strict());
        }

        /**
         * 兼容 v1.6 调用（含 {@code grant_sources}、无 {@code param_constraints}）。
         *
         * <p>参数约束能力 之前这是"最长"的构造器；加上 {@code param_constraints} 之后它变成兼容层，
         * 普通请求（不产出参数约束）走这里，最后一参恒为 null → 键不出现。</p>
         */
        public Response(String decision, List<RowFilter> rowFilters, String reason, String policyVersion,
                        boolean policyVersionExact, String currentPolicyVersion, String decisionPath,
                        boolean denyNotTimeAware, boolean rowFilterExpandable,
                        SubjectContext subjectContext, String dimension,
                        String scopePolicyHash, Instant asOf, Instant asKnownAt,
                        CollectionScope collectionScope, FieldPolicy fieldPolicy,
                        List<String> grantSources) {
            this(decision, rowFilters, reason, policyVersion, policyVersionExact, currentPolicyVersion,
                    decisionPath, denyNotTimeAware, rowFilterExpandable, subjectContext, dimension,
                    scopePolicyHash, asOf, asKnownAt, collectionScope, fieldPolicy, grantSources, null, null, null, null);
        }

        /**
         * 兼容调用（ADR-016 之前）：不含 {@code collection_scope}。
         * 保留这个构造器是为了让已有调用点/测试无需为新增字段改写全部参数。
         */
        public Response(String decision, List<RowFilter> rowFilters, String reason, String policyVersion,
                        boolean policyVersionExact, String currentPolicyVersion, String decisionPath,
                        boolean denyNotTimeAware, boolean rowFilterExpandable,
                        SubjectContext subjectContext, String dimension,
                        String scopePolicyHash, Instant asOf, Instant asKnownAt) {
            this(decision, rowFilters, reason, policyVersion, policyVersionExact, currentPolicyVersion,
                    decisionPath, denyNotTimeAware, rowFilterExpandable, subjectContext, dimension,
                    scopePolicyHash, asOf, asKnownAt, null);
        }

        /** 兼容旧调用（T4 之前）：新增的 §5 字段取 null。 */
        public Response(String decision, List<RowFilter> rowFilters, String reason, String policyVersion,
                        boolean policyVersionExact, String currentPolicyVersion, String decisionPath) {
            this(decision, rowFilters, reason, policyVersion, policyVersionExact, currentPolicyVersion,
                    decisionPath, false, true, null, null, null, null, null, null);
        }

        /** 兼容 T4 之前的调用：尚未解析任职/维度。 */
        public Response(String decision, List<RowFilter> rowFilters, String reason, String policyVersion,
                        boolean policyVersionExact, String currentPolicyVersion, String decisionPath,
                        boolean denyNotTimeAware, boolean rowFilterExpandable) {
            this(decision, rowFilters, reason, policyVersion, policyVersionExact, currentPolicyVersion,
                    decisionPath, denyNotTimeAware, rowFilterExpandable, null, null, null, null, null, null);
        }

        /**
         * 兼容调用：已带 subject_context + dimension，但 §5 的
         * {@code scope_policy_hash / as_of / as_known_at} 由出口统一补齐。
         */
        public Response(String decision, List<RowFilter> rowFilters, String reason, String policyVersion,
                        boolean policyVersionExact, String currentPolicyVersion, String decisionPath,
                        boolean denyNotTimeAware, boolean rowFilterExpandable,
                        SubjectContext subjectContext, String dimension) {
            this(decision, rowFilters, reason, policyVersion, policyVersionExact, currentPolicyVersion,
                    decisionPath, denyNotTimeAware, rowFilterExpandable, subjectContext, dimension,
                    null, null, null);
        }

        public static Response deny(String reason) {
            return new Response("DENY", List.of(), reason, null, false, null, null, false, true);
        }

        public static Response deny(String reason, String decisionPath) {
            return new Response("DENY", List.of(), reason, null, false, null, decisionPath, false, true);
        }
    }

    /**
     * 单个集合的范围计数（ADR-016 §5）。
     *
     * <p>{@code collectionVersion} 与行过滤里的 {@code <id>@<version>} 同源：
     * 回溯的对象是版本，不是名字（D3）。</p>
     */
    public record CollectionRef(String collectionId, int collectionVersion,
                                int reportedCount, int visibleCount, int filteredOutCount) {
    }

    /**
     * 集合范围汇总：{@code filteredOutCount} 是 R1 的强制可解释性字段。
     *
     * <p>同一维度内多个集合按并集累加；{@code collections} 保留逐集合计数，
     * 便于客户看清「哪一条被过滤掉了多少」。</p>
     */
    public record CollectionScope(int reportedCount, int visibleCount, int filteredOutCount,
                                  List<CollectionRef> collections) {
    }

    /**
     * 字段策略中的一个条目（v1.3 S3）。
     *
     * <p>{@code field} 是客户在规则里声明的字段模式原文，内核不解释其业务语义；
     * {@code access} 是机制值。字段名只存在于数据行与这里，不进入代码常量。</p>
     */
    public record FieldAccessEntry(String field, FieldAccess access) {

        public FieldAccessEntry {
            if (field == null || field.isBlank()) {
                throw new IllegalArgumentException("field_policy.fields[].field 不能为空");
            }
            // 未知/空 access 一律收紧为 HIDDEN：宁可多脱敏，不可误放行。
            access = access == null ? FieldAccess.HIDDEN : access;
        }
    }

    /**
     * 字段策略（v1.3 S3）：内核只回答"这个字段该不该给、该不该脱敏"，不返回脱敏后的数据。
     *
     * <p><b>mode 只有 {@code EXPLICIT} 一个值</b>：不提供 {@code ALLOW_ALL}
     * "全部可见"捷径，避免又一个 {@code ALL} 漏洞重演。未声明字段由
     * {@code uncovered} 表达，且只能是 {@code HIDDEN}。</p>
     *
     * <p><b>DENY / 无规则</b>：返回 {@code {"mode":"EXPLICIT","fields":[],"uncovered":"HIDDEN"}}，
     * 与"没有任何字段规则"完全一致。不用 {@code null} 或空对象——那会被调用方误读为
     * "没有限制"。</p>
     *
     * <p>冲突合成（同字段多条规则）由内核取最严：{@code HIDDEN > MASKED > FULL}。</p>
     */
    public record FieldPolicy(String mode, List<FieldAccessEntry> fields, FieldAccess uncovered) {

        /** 唯一允许的 mode：显式规则模式。 */
        public static final String MODE_EXPLICIT = "EXPLICIT";

        public FieldPolicy {
            if (mode == null) {
                mode = MODE_EXPLICIT;
            }
            if (!MODE_EXPLICIT.equals(mode)) {
                throw new IllegalArgumentException(
                        "field_policy.mode 只有 EXPLICIT 一种，不接受：" + mode
                                + "（不提供 ALLOW_ALL/全部可见捷径）");
            }
            fields = fields == null ? List.of() : List.copyOf(fields);
            if (uncovered == null) {
                uncovered = FieldAccess.HIDDEN;
            }
            if (uncovered != FieldAccess.HIDDEN) {
                throw new IllegalArgumentException(
                        "field_policy.uncovered 只能是 HIDDEN（未声明 = 最严），实际：" + uncovered);
            }
        }

        /** 未声明 = 最严：空规则集 / DENY 的唯一合法形态。 */
        public static FieldPolicy strict() {
            return new FieldPolicy(MODE_EXPLICIT, List.of(), FieldAccess.HIDDEN);
        }
    }

    /** 批量判定：最多 100 条；单条失败不拖垮整批。 */
    public record BatchRequest(List<Request> requests) {
    }

    public record BatchItem(int index, Response result, String error) {
    }

    public record BatchResponse(List<BatchItem> items) {
    }

    /**
     * 参数约束条目（契约 §5.1，v2.1 增量）。
     *
     * <p><b>{@code param} 不叫 {@code field}</b>：那是 {@code row_filters} / {@code field_policy}
     * 的行与字段语义；混用会让调用方写错层级。</p>
     *
     * <p><b>{@code value} 的类型由 {@code op} 决定</b>：{@code EQ}/{@code PREFIX} 是 string；
     * {@code IN} 是非空、去重、字典序的 string 数组。不要为了"统一"把单值也包成数组——
     * 那会让调用方多一层拆包，且无法从形状上区分 {@code IN} 与"单个值"。</p>
     */
    public record ParamConstraint(String param, String op, Object value) {
    }

    /**
     * 行级过滤条件（受限 DSL）。
     *
     * <p>{@code op} 只允许 ALL / IN / UNDER / EQ / ISOLATION / COLLECTION 六种；
     * {@code ALL} 必须显式表达（{@code field="*"}），不允许用空数组表示"不限制"——
     * 空数组与"没算出来"在反序列化后无法区分（裁决 Q5）。</p>
     */
    public record RowFilter(String field, String op, String value) {

        public static RowFilter all() {
            return new RowFilter("*", "ALL", null);
        }

        public static RowFilter under(String path) {
            return new RowFilter("org_path", "UNDER", path);
        }

        public static RowFilter eq(String field, String value) {
            return new RowFilter(field, "EQ", value);
        }

        /**
         * ADR-015 D8：多隔离单元租户的 {@code ALL} 必须降级为 {@code ISOLATION}，
         * 由 SDK 调 {@code GET /api/v1/isolation-units/{id}/orgs} 展开为 org_id 集合。
         * 单单元租户仍下发 {@link #all()}，行为不变。
         */
        public static RowFilter isolation(String unitId) {
            return new RowFilter("org_id", "ISOLATION", unitId);
        }

        /**
         * ADR-016 D6：集合行过滤，{@code value} <b>必须带 {@code @version}</b>
         * （{@code "<collection_id>@<version>"}）。
         *
         * <p><b>绝不展开成 {@code IN(...)}</b>：1 万成员 = 上万个绑定参数 + 每请求重算 +
         * 快照漂移窗口；更危险的是空列表容易被下游当 no-op 整表放行。SDK 拿到本 op 后
         * 调展开接口，按返回的空集/非空集处理。</p>
         */
        public static RowFilter collection(String collectionIdAndVersion) {
            return new RowFilter("org_id", "COLLECTION", collectionIdAndVersion);
        }
    }
}
