package com.orgauth.sdk;

/**
 * SDK 支持的 {@code row_filters[].op}（契约 v2.2 / ADR-016 D6）。
 *
 * <p><b>为什么必须枚举化、且未知值一律抛错</b>：{@code op} 决定"这段范围怎么落地"。
 * 若未知值被静默忽略、或当成 {@code ALL}，下游就会得到"不过滤"——这正是历史上
 * 空数组/no-op 整表放行那类越权的同一形态。SDK 3.0 起把"未知 op"变成显式失败：
 * 让接入方在升级时看见它，而不是在线上悄悄放大范围。</p>
 *
 * <p>本枚举只列 SDK <b>确实能展开</b>的 op。中心若下发 SDK 不认识的 op，
 * {@link #fromWire(String)} 必须抛 {@link IllegalArgumentException}，不得回退。</p>
 */
public enum RowFilterOp {

    /** 不限制：必须显式出现（{@code field="*"}），不得用空数组表达。 */
    ALL,

    /** 值在给定集合内（逗号分隔）。 */
    IN,

    /** 组织路径子树：{@code value} 为OrgAuth内部 ltree path，由 SDK 用组织快照展开。 */
    UNDER,

    /** 精确等于。 */
    EQ,

    /**
     * 集合型授权对象（ADR-016 D6）：{@code field="org_id"}，
     * {@code value="<collection_id>@<version>"}。
     *
     * <p><b>本 op 绝不展开成 {@code IN(...)}</b>：1 万成员会产生上万个绑定参数、
     * 每请求重算，并且空列表极易被下游当 no-op 整表放行。调用方必须改调
     * {@link OrgAuthClient#collectionMembers(String, Subject)}，拿"带版本、已按主体过滤"的成员集。</p>
     */
    COLLECTION;

    /**
     * 把 wire 值解析成枚举。
     *
     * @throws IllegalArgumentException {@code op} 为空或不在 SDK 支持集合内 ——
     *         <b>绝不</b>降级为 {@link #ALL} 或静默忽略
     */
    public static RowFilterOp fromWire(String op) {
        if (op == null || op.isBlank()) {
            throw new IllegalArgumentException("row_filter op 不能为空");
        }
        for (RowFilterOp candidate : values()) {
            if (candidate.name().equals(op)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("不支持的 row_filter op：\"" + op + "\"（SDK 3.0 只允许 "
                + "ALL / IN / UNDER / EQ / COLLECTION）。未知 op 一律抛错，绝不当作 ALL 处理——"
                + "把它当 ALL 会让列表接口整表放行");
    }
}
