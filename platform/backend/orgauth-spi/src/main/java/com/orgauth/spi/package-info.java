/**
 * L2 扩展点契约（ADR-014，v1.3 S1）。
 *
 * <h2>四条不可协商的约定</h2>
 * <ol>
 *   <li><b>只提供事实，不提供决定（I3）</b>：本包内<b>不存在</b>也不允许出现
 *       {@code Decision} / {@code CheckResult} / {@code ALLOW} / {@code DENY} 类型。
 *       四个 SPI 的返回值只有三种形态：范围集合、身份上下文、候选人或布尔值。
 *       架构测试 {@code SpiArchitectureTest} 扫描本包与全部实现类的签名，出现即构建失败。</li>
 *   <li><b>只读、无副作用</b>：实现不得写库、不得发同步外部调用、不得持有可变全局状态。</li>
 *   <li><b>失败一律收紧（I4）</b>：异常 / 超时 / 返回 null 由框架统一降级为空集 / false / 空列表，
 *       <b>绝不</b>回落为"跳过该 SPI"（跳过等于让内核用自己的逻辑补位，是收宽）。</li>
 *   <li><b>零框架依赖</b>：本包不依赖 Spring / MyBatis / 任何内核模块，
 *       保证 L3 外挂包的受限 classloader 只暴露 {@code spi + contract + JDK} 就能编译与运行。</li>
 * </ol>
 *
 * <p><b>默认实现语义 = "无扩展"</b>：{@code defaults} 子包里的四个实现一律返回
 * {@code absent()}，表示"本扩展点未参与判定"。它不等于空集，也不等于 false——
 * 内核据此<b>保持当前行为不变</b>（v1.2 判定结果逐条一致）。只有"已注册但失败"才降级为收紧值。</p>
 */
package com.orgauth.spi;
