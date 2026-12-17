package com.orgauth.spi;

/**
 * E1 · 范围解析（ADR-014）：主体 + 资源 → 组织范围。
 *
 * <p><b>契约</b>：只回答"在某维度下可见哪些组织"，不回答"是否放行"。
 * 返回类型 {@link ScopeResult} 里没有 decision 类型、没有 ALLOW/DENY —— 这不是编码风格，
 * 而是 I3 的<b>类型级</b>保证：扩展连"拒绝"这个值都表达不出来，只能让集合变小或变大。</p>
 *
 * <p><b>失败语义</b>：抛异常 / 超时 / 返回 null → 框架按 {@link ScopeKind#EMPTY} 收紧，
 * 不回落"跳过该 SPI"。空集合同样收敛为 EMPTY。</p>
 *
 * <p><b>隔离不变式（I5）</b>：本 SPI 只在隔离闸门<b>之后</b>被调用，产出的范围仍须叠加
 * 内核的隔离单元与维度边界；扩展不能自行宣布跨单元可见。</p>
 */
@SpiContract(version = "1.0")
public interface ScopeResolver extends SpiExtension {

    ScopeResult resolve(ScopeRequest request);
}
