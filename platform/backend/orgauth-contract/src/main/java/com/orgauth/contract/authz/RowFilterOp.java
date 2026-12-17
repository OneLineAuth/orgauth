package com.orgauth.contract.authz;

/**
 * 行级过滤条件 op —— 契约 §7 冻结：{@code ALL / IN / UNDER / EQ}。
 *
 * <p><b>为什么必须枚举化，且 ALL 必须携带 value=null 的对象</b>：
 * 契约明确"ALL 用 {"field":"*","op":"ALL","value":null}，禁止空数组表示不限制"。
 * 用空数组表示"不限制"是个经典歧义：它是"没有过滤条件"还是"过滤后没有匹配项"？
 * 历史上这个歧义直接导致过越权（下游把空数组当成 no-op，直接放过）。
 * 用显式 ALL 值，下游必须显式处理"不限制"，写错就编译不过/抛异常。
 */
public enum RowFilterOp {

    /** 不限制；必须配 field="*" 且 value=null。 */
    ALL,

    /** 值在给定集合内。 */
    IN,

    /** 在给定节点（含子树）之下；value 为 ltree path，如 'OU-A.OU-B'。 */
    UNDER,

    /** 精确等于。 */
    EQ,

    /**
     * 隔离单元（ADR-015 D8）：{@code field="org_id"}、{@code value=<isolation_unit_id>}。
     * 下游必须调 {@code GET /api/v1/isolation-units/{id}/orgs} 展开为该单元的 org_id 集合，
     * 不得把本 op 当作 {@code ALL} 处理——那会让列表接口整表放行。
     */
    ISOLATION
}
