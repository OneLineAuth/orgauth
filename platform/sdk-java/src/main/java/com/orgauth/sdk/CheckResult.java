package com.orgauth.sdk;

import java.util.List;
import java.util.Objects;

/**
 * 判定结果（SDK 侧的不可变视图）。
 *
 * <p><b>{@code degraded} 为什么必须暴露给业务方</b>：
 * 降级期间 SDK 读的是本地快照，判定依据可能与中心不一致。业务方需要知道
 * "这次判定是降级给出的"，才能决定是否提示用户、是否放宽交互、是否落一条告警。
 * 把这个信息藏起来，等于让业务方以为一切正常。</p>
 */
public final class CheckResult {

    private final boolean allowed;
    private final List<RowFilter> rowFilters;
    private final String reason;
    /**
     * 快照/缓存对账用的策略版本：优先取响应里的 {@code current_policy_version}，
     * 老中心没有该字段时回退到 {@code policy_version}（S5 过渡期双读）。
     */
    private final String policyVersion;
    /**
     * 中心的 {@code policy_version} 是否精确等于"判定当时那个版本"。
     * 当前中心无版本历史表，恒为 false；老响应缺字段时也为 false（不臆断为精确）。
     */
    private final boolean policyVersionExact;
    private final boolean degraded;
    /**
     * 中心回带的判定路径：{@code FAST} / {@code TEMPORAL}。老中心不返回该字段时为 null，
     * 按"未知路径"处理（不臆断为 FAST）。
     */
    private final String decisionPath;
    /**
     * 契约 v2.0 §5：这次判定以哪条任职做的（200 含 DENY 恒有）。
     * 老中心不返回该字段时为 null，按"举证信息缺失"处理，不臆造。
     */
    private final SubjectContext subjectContext;
    /**
     * 契约 v2.0 §5：实际生效维度（含 0 维租户回落 {@code default}），不是请求回显。
     * 老中心不返回该字段时为 null。
     */
    private final String dimension;
    /**
     * 契约 v2.2 / ADR-016 §5：本次判定命中的集合范围计数。
     * 未命中任何 {@code COLLECTION} 策略、或老中心不返回 {@code collection_scope} 时为 null
     * （不是"0 个成员"——缺字段与计数为 0 必须能区分）。
     */
    private final CollectionScope collectionScope;
    /**
     * 契约 v1.3 S3：字段策略。恒非 null——老中心不返回该字段时取
     * {@link FieldPolicy#strict()}（全部字段按未声明处理 = HIDDEN），
     * 绝不回落到"全部可见"。
     */
    private final FieldPolicy fieldPolicy;

    public CheckResult(boolean allowed, List<RowFilter> rowFilters, String reason,
                       String policyVersion, boolean degraded) {
        this(allowed, rowFilters, reason, policyVersion, false, degraded, null);
    }

    public CheckResult(boolean allowed, List<RowFilter> rowFilters, String reason,
                       String policyVersion, boolean policyVersionExact, boolean degraded) {
        this(allowed, rowFilters, reason, policyVersion, policyVersionExact, degraded, null);
    }

    public CheckResult(boolean allowed, List<RowFilter> rowFilters, String reason,
                       String policyVersion, boolean policyVersionExact, boolean degraded,
                       String decisionPath) {
        this(allowed, rowFilters, reason, policyVersion, policyVersionExact, degraded,
                decisionPath, null, null);
    }

    /** 契约 v2.0 完整构造器：在旧字段之后追加任职会话与生效维度。 */
    public CheckResult(boolean allowed, List<RowFilter> rowFilters, String reason,
                       String policyVersion, boolean policyVersionExact, boolean degraded,
                       String decisionPath, SubjectContext subjectContext, String dimension) {
        this(allowed, rowFilters, reason, policyVersion, policyVersionExact, degraded,
                decisionPath, subjectContext, dimension, null);
    }

    /**
     * 契约 v2.2 兼容构造器：在 v2.0 字段之后追加 {@code collection_scope}，
     * 不含 v1.3 的 {@code field_policy}。
     *
     * <p>默认值取最严：调用点没有字段策略时，不能替业务方放行任何字段。</p>
     */
    public CheckResult(boolean allowed, List<RowFilter> rowFilters, String reason,
                       String policyVersion, boolean policyVersionExact, boolean degraded,
                       String decisionPath, SubjectContext subjectContext, String dimension,
                       CollectionScope collectionScope) {
        this(allowed, rowFilters, reason, policyVersion, policyVersionExact, degraded,
                decisionPath, subjectContext, dimension, collectionScope, FieldPolicy.strict());
    }

    /** 契约 v1.3 完整构造器：在 v2.2 字段之后追加 {@code field_policy}（S3）。 */
    public CheckResult(boolean allowed, List<RowFilter> rowFilters, String reason,
                       String policyVersion, boolean policyVersionExact, boolean degraded,
                       String decisionPath, SubjectContext subjectContext, String dimension,
                       CollectionScope collectionScope, FieldPolicy fieldPolicy) {
        this.allowed = allowed;
        this.rowFilters = rowFilters == null ? List.of() : List.copyOf(rowFilters);
        this.reason = reason;
        this.policyVersion = policyVersion;
        this.policyVersionExact = policyVersionExact;
        this.degraded = degraded;
        this.decisionPath = decisionPath;
        this.subjectContext = subjectContext;
        this.dimension = dimension;
        this.collectionScope = collectionScope;
        this.fieldPolicy = fieldPolicy == null ? FieldPolicy.strict() : fieldPolicy;
    }

    /** Fail-closed：任何无法确定的情况都调它，绝不产出 ALLOW。 */
    public static CheckResult deny(String reason) {
        return new CheckResult(false, List.of(), reason, null, false, true);
    }

    public boolean isAllowed() {
        return allowed;
    }

    public List<RowFilter> getRowFilters() {
        return rowFilters;
    }

    public String getReason() {
        return reason;
    }

    public String getPolicyVersion() {
        return policyVersion;
    }

    public boolean isDegraded() {
        return degraded;
    }

    public boolean isPolicyVersionExact() {
        return policyVersionExact;
    }

    public String getDecisionPath() {
        return decisionPath;
    }

    /**
     * 这次判定以哪条任职做的；老中心未返回 {@code subject_context} 时为 {@code null}。
     *
     * <p>契约 v2.0 §5 要求 200 恒有；拿到 null 说明中心版本落后或报文不完整，
     * 依赖它做审计/举证的调用方应显式处理，不能假设有值。</p>
     */
    public SubjectContext getSubjectContext() {
        return subjectContext;
    }

    /** 实际生效维度（含回落 {@code default}）；老中心未返回时为 {@code null}。 */
    public String getDimension() {
        return dimension;
    }

    /**
     * 本次判定命中的集合范围计数（ADR-016 §5 / R1）；未命中或老中心未返回时为 {@code null}。
     *
     * <p>业务方应把 {@link CollectionScope#filteredOutCount()} 一并展示/告警：
     * 过滤是"静默收窄"，只给可见集而不给被过滤数，等于让客户以为成员都在范围内。</p>
     */
    public CollectionScope getCollectionScope() {
        return collectionScope;
    }

    /**
     * 本次判定的字段策略（契约 v1.3 S3）：只回答"该不该给、该不该脱敏"，不含脱敏数据。
     *
     * <p>恒非 null；老中心不返回时为 {@link FieldPolicy#strict()}（未声明 = HIDDEN）。</p>
     */
    public FieldPolicy getFieldPolicy() {
        return fieldPolicy;
    }

    /**
     * 本次判定是否走了历史回放路径（中心 {@code decision_path=TEMPORAL}）。
     *
     * <p>TEMPORAL 判定里的 {@code UNDER} 是"判定当时"的组织树，不能用今天的快照展开；
     * {@link RowFilterExpander#expand(CheckResult, RowFilter)} 会据此拒绝。</p>
     */
    public boolean isTemporal() {
        return "TEMPORAL".equals(decisionPath);
    }

    public CheckResult withDegraded(boolean value) {
        return new CheckResult(allowed, rowFilters, reason, policyVersion, policyVersionExact, value,
                decisionPath, subjectContext, dimension, collectionScope, fieldPolicy);
    }

    @Override
    public String toString() {
        return "CheckResult{allowed=" + allowed + ", reason='" + reason + "', policyVersion='"
                + policyVersion + "', policyVersionExact=" + policyVersionExact
                + ", degraded=" + degraded + ", decisionPath='" + decisionPath
                + "', subjectContext=" + subjectContext + ", dimension='" + dimension
                + "', collectionScope=" + collectionScope + ", fieldPolicy=" + fieldPolicy
                + ", rowFilters=" + rowFilters + '}';
    }

    /**
     * 行级过滤条件（对应契约 §7 的受限 DSL，v2.2 起含 {@code COLLECTION}）。
     *
     * <p><b>业务方禁止自己解析 {@code UNDER} / {@code COLLECTION}</b>：
     * {@code UNDER} 的 value 是OrgAuth内部的 ltree 路径，必须用 {@link RowFilterExpander} 展开；
     * {@code COLLECTION} 则必须调 {@link OrgAuthClient#collectionMembers(String, Subject)}
     * 拿"带版本、已按主体过滤"的成员集，<b>不得</b>展开成 {@code IN(...)}。</p>
     *
     * <p>{@code op} 不做白名单校验（未知 op 必须能被承载并原样暴露，否则会在解析期被迫
     * 选择"忽略"或"当 ALL"）；真正的失败点是 {@link RowFilterOp#fromWire(String)} /
     * {@link RowFilterExpander}，那里对未知 op 一律抛异常。</p>
     */
    public record RowFilter(String field, String op, String value) {

        public RowFilter {
            Objects.requireNonNull(op, "op 不能为空");
            if ("COLLECTION".equals(op)) {
                parseCollectionVersion(value);
            }
        }

        /**
         * ADR-016 D6：{@code op=COLLECTION}，{@code value="<collection_id>@<version>"}。
         *
         * @throws IllegalArgumentException value 未带 {@code @version} 或版本不是非负整数
         */
        public static RowFilter collection(String collectionIdAndVersion) {
            return new RowFilter("org_id", "COLLECTION", collectionIdAndVersion);
        }

        /** 集合 ID（{@code op=COLLECTION} 时可用）。 */
        public String collectionId() {
            requireCollectionOp();
            return value.substring(0, value.lastIndexOf('@'));
        }

        /** 集合版本（{@code op=COLLECTION} 时可用）。 */
        public int collectionVersion() {
            requireCollectionOp();
            return parseCollectionVersion(value);
        }

        private void requireCollectionOp() {
            if (!"COLLECTION".equals(op)) {
                throw new IllegalStateException("只有 op=COLLECTION 才有集合 ID/版本，当前 op=" + op);
            }
        }

        private static int parseCollectionVersion(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(
                        "COLLECTION 的 value 不能为空，必须为 <collection_id>@<version>");
            }
            int at = value.lastIndexOf('@');
            if (at <= 0 || at == value.length() - 1) {
                throw new IllegalArgumentException(
                        "COLLECTION 的 value 必须带 @version（形如 COL-1@3），实际为：" + value
                                + "。无版本无法回溯，服务端不会产出；SDK 拒绝猜测当前版本");
            }
            String version = value.substring(at + 1);
            try {
                int parsed = Integer.parseInt(version);
                if (parsed < 0) {
                    throw new NumberFormatException("negative");
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "COLLECTION 的版本必须是非负整数（形如 COL-1@3），实际为：" + value);
            }
        }
    }
}
