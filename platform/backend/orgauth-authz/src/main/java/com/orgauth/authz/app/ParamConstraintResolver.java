package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.ParamConstraintRow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 参数约束求交与校验（参数约束 / 契约 §5.1）。
 *
 * <p><b>本类是一条纯函数链，不碰数据库、不碰 Spring</b>：输入是两边的规则行与调用方参数，
 * 输出是"最终约束 + 结论"。这样做是为了让"求交只能变严"这条红线可以被
 * <b>方向性测试</b>直接锁住（枚举候选值，断言交集的解 ⊆ 任一侧），而不是靠人读代码。</p>
 *
 * <p><b>三条硬规则（违反即缺陷）：</b></p>
 * <ol>
 *   <li><b>同一 param 的多条规则两两求交</b>，不同 op 之间也走同一张表。
 *       <b>禁止</b>"最后一条生效"、<b>禁止</b>按 op 优先级只取一条——那会让"配置越加越严"的
 *       假设失效，且结果依赖行顺序（不可复现）。</li>
 *   <li><b>求交为空 = 该侧不可满足</b> → {@link Result#CONFLICT}，由调用方转成
 *       {@code PARAM_CONSTRAINT_CONFLICT}。</li>
 *   <li><b>非法配置一律不可满足</b>：未知 op、值的 JSON 形态不对、空串——都当冲突，
 *       绝不当"没有约束"（静默放行是方向性错误）。</li>
 * </ol>
 */
final class ParamConstraintResolver {

    /** 结论。契约 §5.1 规定：仅这 5 个值。 */
    enum Result {
        /** 两侧都没有约束。 */
        NONE,
        /** 有约束且调用方参数满足。 */
        SATISFIED,
        /** 约束之间不可满足（含非法配置）。 */
        CONFLICT,
        /** 声明了约束但调用方没给该参数。 */
        MISSING,
        /** 调用方给了参数但不满足。 */
        VIOLATED
    }

    /** 第一版支持的算子（其余一律不可满足）。 */
    private static final String OP_EQ = "EQ";
    private static final String OP_IN = "IN";
    private static final String OP_PREFIX = "PREFIX";
    /**
     * 字符串后缀（v2.2）。
     *
     * <p><b>为什么必须是独立算子而不是"换个方向的前缀"</b>：域名限定（{@code @company.com}）
     * 是 send_mail 最常见的约束，用 {@code PREFIX} 表达不了（邮箱以本地部分开头）；
     * 而把 {@code PREFIX} 改成"域名语义"又会让 {@code db.} 这类按名字前缀的场景失真。
     * 一个 op 两种语义是排查地狱，所以分成两个算子，各自字节精确。</p>
     */
    private static final String OP_SUFFIX = "SUFFIX";

    private static final ObjectMapper JSON = new ObjectMapper();

    private ParamConstraintResolver() {
    }

    /**
     * 一次完整求解。
     *
     * @param agentRows      Agent 侧命中的规则行（可为空，不可为 null）
     * @param delegatorRows  委托人侧命中的规则行（可为空，不可为 null）
     * @param suppliedParams 调用方在 {@code resource.context_attributes} 里带的参数
     */
    static Outcome resolve(List<ParamConstraintRow> agentRows,
                           List<ParamConstraintRow> delegatorRows,
                           Map<String, String> suppliedParams) {
        Side agentSide = mergeSameSide(agentRows);
        Side delegatorSide = mergeSameSide(delegatorRows);

        if (agentSide.failedParam != null) {
            return Outcome.conflict(agentSide.toList(), delegatorSide.toList(),
                    agentSide.failedParam, "AGENT_SIDE_UNSATISFIABLE: " + agentSide.detail);
        }
        if (delegatorSide.failedParam != null) {
            return Outcome.conflict(agentSide.toList(), delegatorSide.toList(),
                    delegatorSide.failedParam, "DELEGATOR_SIDE_UNSATISFIABLE: " + delegatorSide.detail);
        }

        // 跨侧求交：参数的并集逐个处理；只有一侧有 → 保留该侧（约束只可能更严）。
        TreeSet<String> params = new TreeSet<>();
        params.addAll(agentSide.constraints.keySet());
        params.addAll(delegatorSide.constraints.keySet());

        Map<String, CheckDtos.ParamConstraint> effective = new LinkedHashMap<>();
        for (String param : params) {
            CheckDtos.ParamConstraint left = agentSide.constraints.get(param);
            CheckDtos.ParamConstraint right = delegatorSide.constraints.get(param);
            CheckDtos.ParamConstraint merged;
            if (left == null) {
                merged = right;
            } else if (right == null) {
                merged = left;
            } else {
                merged = intersect(left, right);
            }
            if (merged == null) {
                return Outcome.conflict(agentSide.toList(), delegatorSide.toList(), param,
                        "CROSS_SIDE_UNSATISFIABLE: agent=" + describe(left) + " delegator=" + describe(right));
            }
            effective.put(param, merged);
        }

        List<CheckDtos.ParamConstraint> effectiveList = List.copyOf(effective.values());
        if (effectiveList.isEmpty()) {
            return new Outcome(agentSide.toList(), delegatorSide.toList(), List.of(), Result.NONE,
                    null, null);
        }

        // 调用方参数校验：缺失 → MISSING；不满足 → VIOLATED。顺序固定（参数名字典序）。
        for (CheckDtos.ParamConstraint constraint : effectiveList) {
            String supplied = suppliedParams == null ? null : suppliedParams.get(constraint.param());
            if (supplied == null || supplied.isBlank()) {
                return new Outcome(agentSide.toList(), delegatorSide.toList(), List.of(),
                        Result.MISSING, constraint.param(), "PARAM_NOT_PROVIDED");
            }
            if (!satisfies(constraint, supplied)) {
                return new Outcome(agentSide.toList(), delegatorSide.toList(), List.of(),
                        Result.VIOLATED, constraint.param(), "SUPPLIED_VALUE_REJECTED");
            }
        }
        return new Outcome(agentSide.toList(), delegatorSide.toList(), effectiveList,
                Result.SATISFIED, null, null);
    }

    /**
     * 两侧约束求交（契约 §5.1 的求交表）。
     *
     * @return {@code null} 表示**不可满足**（跨形态、互不为前缀、IN 无交集等）
     */
    static CheckDtos.ParamConstraint intersect(CheckDtos.ParamConstraint left,
                                               CheckDtos.ParamConstraint right) {
        if (left == null || right == null) {
            return null;
        }
        String opLeft = normalizeOp(left.op());
        String opRight = normalizeOp(right.op());
        if (opLeft == null || opRight == null) {
            return null;   // 未知 op：不可满足（fail-closed）
        }
        String param = left.param();
        if (param == null || !param.equals(right.param())) {
            return null;   // 不同参数之间不该求交（调用方保证按 param 分组）
        }

        if (OP_EQ.equals(opLeft) && OP_EQ.equals(opRight)) {
            Object l = left.value();
            Object r = right.value();
            return equalValues(l, r) ? new CheckDtos.ParamConstraint(param, OP_EQ, l) : null;
        }
        if (OP_EQ.equals(opLeft) && OP_IN.equals(opRight)) {
            return inContains(right.value(), asString(left.value()))
                    ? new CheckDtos.ParamConstraint(param, OP_EQ, left.value()) : null;
        }
        if (OP_IN.equals(opLeft) && OP_EQ.equals(opRight)) {
            return inContains(left.value(), asString(right.value()))
                    ? new CheckDtos.ParamConstraint(param, OP_EQ, right.value()) : null;
        }
        if (OP_IN.equals(opLeft) && OP_IN.equals(opRight)) {
            List<String> intersection = new ArrayList<>(asStringList(left.value()));
            intersection.retainAll(asStringList(right.value()));
            if (intersection.isEmpty()) {
                return null;
            }
            return new CheckDtos.ParamConstraint(param, OP_IN, sortedDistinct(intersection));
        }
        if (OP_PREFIX.equals(opLeft) && OP_PREFIX.equals(opRight)) {
            String l = asString(left.value());
            String r = asString(right.value());
            if (l == null || r == null) {
                return null;
            }
            // 更长的前缀更严；互不为前缀 → 无交集
            if (r.startsWith(l)) {
                return new CheckDtos.ParamConstraint(param, OP_PREFIX, r);
            }
            if (l.startsWith(r)) {
                return new CheckDtos.ParamConstraint(param, OP_PREFIX, l);
            }
            return null;
        }
        if (OP_PREFIX.equals(opLeft) && OP_EQ.equals(opRight)) {
            String prefix = asString(left.value());
            String value = asString(right.value());
            return prefix != null && value != null && value.startsWith(prefix)
                    ? new CheckDtos.ParamConstraint(param, OP_EQ, value) : null;
        }
        if (OP_EQ.equals(opLeft) && OP_PREFIX.equals(opRight)) {
            return intersect(right, left);
        }
        if (OP_PREFIX.equals(opLeft) && OP_IN.equals(opRight)) {
            return filterByPrefix(left.value(), right.value(), param);
        }
        if (OP_IN.equals(opLeft) && OP_PREFIX.equals(opRight)) {
            return filterByPrefix(right.value(), left.value(), param);
        }
        // ------------------------------------------------------------------
        // SUFFIX（v2.2）：与 PREFIX 严格分开，禁止互相"推理"
        // ------------------------------------------------------------------
        if (OP_SUFFIX.equals(opLeft) && OP_SUFFIX.equals(opRight)) {
            String l = asString(left.value());
            String r = asString(right.value());
            if (l == null || r == null) {
                return null;
            }
            // 更长的后缀更严；互不为后缀 → 无交集
            if (r.endsWith(l)) {
                return new CheckDtos.ParamConstraint(param, OP_SUFFIX, r);
            }
            if (l.endsWith(r)) {
                return new CheckDtos.ParamConstraint(param, OP_SUFFIX, l);
            }
            return null;
        }
        if (OP_SUFFIX.equals(opLeft) && OP_EQ.equals(opRight)) {
            String suffix = asString(left.value());
            String value = asString(right.value());
            return suffix != null && value != null && value.endsWith(suffix)
                    ? new CheckDtos.ParamConstraint(param, OP_EQ, value) : null;
        }
        if (OP_EQ.equals(opLeft) && OP_SUFFIX.equals(opRight)) {
            return intersect(right, left);
        }
        if (OP_SUFFIX.equals(opLeft) && OP_IN.equals(opRight)) {
            return filterBySuffix(left.value(), right.value(), param);
        }
        if (OP_IN.equals(opLeft) && OP_SUFFIX.equals(opRight)) {
            return filterBySuffix(right.value(), left.value(), param);
        }
        // PREFIX ∩ SUFFIX（任一顺序）：一律不可满足。
        // 不做"既以前缀开头又以后缀结尾"的推理——那等于自己发明一种正则语义，
        // 且结果集无法用现有 wire 形态表达。
        if ((OP_PREFIX.equals(opLeft) && OP_SUFFIX.equals(opRight))
                || (OP_SUFFIX.equals(opLeft) && OP_PREFIX.equals(opRight))) {
            return null;
        }
        return null;   // 理论上不可达（穷尽 4×4 组合）
    }

    /** 单个值是否满足约束；约束本身非法时返回 false（fail-closed）。 */
    static boolean satisfies(CheckDtos.ParamConstraint constraint, String value) {
        if (constraint == null || value == null) {
            return false;
        }
        String op = normalizeOp(constraint.op());
        if (op == null) {
            return false;
        }
        switch (op) {
            case OP_EQ:
                return value.equals(asString(constraint.value()));
            case OP_PREFIX: {
                String prefix = asString(constraint.value());
                return prefix != null && value.startsWith(prefix);
            }
            case OP_SUFFIX: {
                String suffix = asString(constraint.value());
                return suffix != null && value.endsWith(suffix);
            }
            case OP_IN:
                return inContains(constraint.value(), value);
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------ 同侧合并

    /** 一侧的合并结果；{@code failedParam != null} 表示该侧不可满足。 */
    private static Side mergeSameSide(List<ParamConstraintRow> rows) {
        Map<String, CheckDtos.ParamConstraint> merged = new TreeMap<>();
        if (rows == null || rows.isEmpty()) {
            return new Side(merged, null, null);
        }
        for (ParamConstraintRow row : rows) {
            if (row == null) {
                continue;
            }
            String param = trimToNull(row.getParamName());
            if (param == null) {
                // 空参数名不表达任何可执行语义，但也不能静默丢弃（丢弃=放松）：
                // 记成"不可满足"，逼配置方修正。
                return new Side(merged, "", "EMPTY_PARAM_NAME");
            }
            CheckDtos.ParamConstraint incoming = toConstraint(row);
            if (incoming == null) {
                return new Side(merged, param, "INVALID_RULE(" + row.getConstraintId() + ")");
            }
            CheckDtos.ParamConstraint current = merged.get(param);
            if (current == null) {
                merged.put(param, incoming);
                continue;
            }
            CheckDtos.ParamConstraint intersection = intersect(current, incoming);
            if (intersection == null) {
                return new Side(merged, param, "SAME_SIDE_RULES_CONFLICT");
            }
            merged.put(param, intersection);
        }
        return new Side(merged, null, null);
    }

    /** 规则行 → wire 约束；形态不合法返回 null（由调用方转成冲突）。 */
    private static CheckDtos.ParamConstraint toConstraint(ParamConstraintRow row) {
        String op = normalizeOp(row.getOp());
        if (op == null) {
            return null;
        }
        String raw = row.getValueJson();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = JSON.readTree(raw);
        } catch (Exception e) {
            return null;
        }
        if (OP_IN.equals(op)) {
            if (node == null || !node.isArray() || node.isEmpty()) {
                return null;
            }
            List<String> values = new ArrayList<>();
            for (JsonNode item : node) {
                if (!item.isTextual() || item.asText().isBlank()) {
                    return null;
                }
                values.add(item.asText());
            }
            return new CheckDtos.ParamConstraint(trimToNull(row.getParamName()), OP_IN,
                    sortedDistinct(values));
        }
        // EQ / PREFIX：必须是单个非空字符串
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            return null;
        }
        return new CheckDtos.ParamConstraint(trimToNull(row.getParamName()), op, node.asText());
    }

    // ------------------------------------------------------------------ 小工具

    private static CheckDtos.ParamConstraint filterByPrefix(Object prefixValue, Object inValue,
                                                            String param) {
        String prefix = asString(prefixValue);
        if (prefix == null) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String candidate : asStringList(inValue)) {
            if (candidate.startsWith(prefix)) {
                kept.add(candidate);
            }
        }
        if (kept.isEmpty()) {
            return null;
        }
        return new CheckDtos.ParamConstraint(param, OP_IN, sortedDistinct(kept));
    }

    private static CheckDtos.ParamConstraint filterBySuffix(Object suffixValue, Object inValue,
                                                            String param) {
        String suffix = asString(suffixValue);
        if (suffix == null) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String candidate : asStringList(inValue)) {
            if (candidate.endsWith(suffix)) {
                kept.add(candidate);
            }
        }
        if (kept.isEmpty()) {
            return null;
        }
        return new CheckDtos.ParamConstraint(param, OP_IN, sortedDistinct(kept));
    }

    private static String normalizeOp(String op) {
        String normalized = trimToNull(op);
        if (normalized == null) {
            return null;
        }
        normalized = normalized.toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case OP_EQ, OP_IN, OP_PREFIX, OP_SUFFIX -> normalized;
            default -> null;
        };
    }

    private static boolean inContains(Object value, String candidate) {
        if (candidate == null) {
            return false;
        }
        return asStringList(value).contains(candidate);
    }

    /** 只接受字符串；其它类型（数字/对象/布尔）一律视为不合法。 */
    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    /** 只接受字符串数组；单值字符串不在这里兜底（兜底=放松）。 */
    private static List<String> asStringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s) {
                result.add(s);
            }
        }
        return result;
    }

    private static boolean equalValues(Object left, Object right) {
        return left instanceof String l && right instanceof String r && l.equals(r);
    }

    private static List<String> sortedDistinct(List<String> values) {
        return List.copyOf(new TreeSet<>(values));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String describe(CheckDtos.ParamConstraint constraint) {
        return constraint == null ? "null"
                : constraint.op() + "(" + constraint.value() + ")";
    }

    /** 一侧的合并结果。 */
    private record Side(Map<String, CheckDtos.ParamConstraint> constraints,
                        String failedParam, String detail) {
        List<CheckDtos.ParamConstraint> toList() {
            return List.copyOf(constraints.values());
        }
    }

    /**
     * 一次求解的完整结果。
     *
     * <p>{@code agentConstraints} / {@code delegatorConstraints} 是两侧<b>原始</b>（已按同侧求交表
     * 合并后）的约束 —— 响应里 DENY 只给 {@code []}，但日志必须能回答"当时两侧分别允许什么"。</p>
     */
    record Outcome(List<CheckDtos.ParamConstraint> agentConstraints,
                   List<CheckDtos.ParamConstraint> delegatorConstraints,
                   List<CheckDtos.ParamConstraint> effective,
                   Result result,
                   String failedParam,
                   String detail) {

        static Outcome conflict(List<CheckDtos.ParamConstraint> agent,
                                List<CheckDtos.ParamConstraint> delegator,
                                String param, String detail) {
            return new Outcome(agent, delegator, List.of(), Result.CONFLICT, param, detail);
        }
    }
}
