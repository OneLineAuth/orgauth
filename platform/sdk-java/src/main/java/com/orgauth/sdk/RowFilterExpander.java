package com.orgauth.sdk;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 把 {@code row_filters} 展开成业务库能用的主键集合。
 *
 * <p><b>为什么必须由 SDK 做，而不是业务方自己解析</b>（《Gate1-QA裁决单》Q6）：
 * {@code UNDER} 的 value 是OrgAuth内部的 ltree 路径（ADR-009：label 是 org_unit_id），
 * 业务库既没有 ltree，也不该知道这个编码方案。业务方一旦自己按点号切分拼 SQL，
 * 就等于把内部结构固化成外部依赖，之后OrgAuth想换路径编码就得改所有接入方。</p>
 *
 * <p>业务库拿到的应该是 {@code org_id IN (...)}，而不是路径字符串。</p>
 */
public final class RowFilterExpander {

    /** 展开上限：超过就说明这个用户在管超大子树，应该改用"按路径前缀"或分页，而不是塞几千个 id。 */
    public static final int MAX_IDS = 5000;

    /** path → 该路径子树下的 org_unit_id 列表（含自身）。由调用方按需缓存。 */
    private final java.util.function.Function<String, List<String>> subtreeLookup;

    public RowFilterExpander(java.util.function.Function<String, List<String>> subtreeLookup) {
        this.subtreeLookup = Objects.requireNonNull(subtreeLookup, "subtreeLookup 不能为空");
    }

    /**
     * 展开一个过滤条件。
     *
     * <p>SDK 3.0 起，{@code op} 先经 {@link RowFilterOp#fromWire(String)} 做白名单校验：
     * <b>未知 op 一律抛异常</b>，既不当 {@code ALL}，也不返回 {@code empty}。</p>
     *
     * @return {@code empty} 表示"不限制"（对应 {@code ALL}）；否则是可直接用于
     *         {@code IN (...)} 的 id 列表
     * @throws IllegalArgumentException 未知 op —— 绝不能让"看不懂的 op"变成"不过滤"
     * @throws IllegalStateException    UNDER 路径查不到或超限（"展开失败"与"没有数据"
     *         在业务侧含义完全不同）；或 op=COLLECTION（不可在此展开，须走
     *         {@link OrgAuthClient#collectionMembers(String, Subject)}）
     */
    public Optional<List<String>> expand(CheckResult.RowFilter filter) {
        Objects.requireNonNull(filter, "filter 不能为空");
        RowFilterOp op = RowFilterOp.fromWire(filter.op());
        return switch (op) {
            case ALL -> Optional.empty();
            case EQ -> Optional.of(List.of(filter.value()));
            case IN -> Optional.of(List.of(filter.value().split(",")));
            case COLLECTION -> throw new IllegalStateException(
                    "COLLECTION 不展开为 IN(...)：value=" + filter.value()
                            + " 是集合引用而不是成员列表。请调 OrgAuthClient.collectionMembers("
                            + "collectionRef, subject) 走带版本、按主体过滤的展开接口；"
                            + "空结果必须当空集，不得当\"不过滤\"");
            case UNDER -> expandUnder(filter);
        };
    }

    /**
     * 展开判定结果里的一个过滤条件（S7）。
     *
     * <p><b>为什么需要这个重载</b>：{@code TEMPORAL} 判定的 {@code UNDER} 路径是"判定当时"
     * 的组织树快照。用它去套今天的组织快照，会静默返回一棵已经变过的树——历史上某人可能
     * 只能看 A 部门，今天 A 部门又并入了 B 部门，展开结果就会多给数据。所以这里必须
     * <b>抛异常</b>，让业务方显式改用与判定时点一致的组织快照，而不是把今天的树当成当时的树。</p>
     *
     * @throws IllegalStateException 传入的是 TEMPORAL 判定结果且过滤条件为 {@code UNDER}
     */
    public Optional<List<String>> expand(CheckResult result, CheckResult.RowFilter filter) {
        Objects.requireNonNull(result, "result 不能为空");
        Objects.requireNonNull(filter, "filter 不能为空");
        if (result.isTemporal() && "UNDER".equals(filter.op())) {
            throw new IllegalStateException(
                    "历史判定的 UNDER 不能用当前组织快照展开：decision_path=TEMPORAL 的 row_filters"
                            + " 依赖判定当时的组织树（当前快照可能已变化）。请改用与判定时点一致的"
                            + "组织快照，或改用中心返回的 visible-orgs 结果；path=" + filter.value());
        }
        return expand(filter);
    }

    private Optional<List<String>> expandUnder(CheckResult.RowFilter filter) {
        List<String> ids = subtreeLookup.apply(filter.value());
        if (ids == null || ids.isEmpty()) {
            throw new IllegalStateException("UNDER 路径查不到任何组织：" + filter.value()
                    + "（SDK 与中心的组织树快照可能不一致，请先同步再重试）");
        }
        if (ids.size() > MAX_IDS) {
            throw new IllegalStateException("UNDER 展开超过 " + MAX_IDS + " 个组织（实际 " + ids.size() + "）："
                    + filter.value() + "。请改用分段查询，或在业务侧限制范围粒度");
        }
        return Optional.of(List.copyOf(ids));
    }
}
