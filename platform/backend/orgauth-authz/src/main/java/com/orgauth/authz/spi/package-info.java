/**
 * L2 扩展点（SPI）适配层：加载、排序、超时、降级、审计。
 *
 * <h2>为什么单独一层</h2>
 * <p>{@code com.orgauth.spi} 是<b>对外契约</b>（零依赖、可被外挂包单独看见），
 * 本包是<b>内核侧适配</b>：它认识 Spring、认识内核的判定上下文，但<b>不认识</b> Mapper / 实体
 * （架构测试 G7_10）。客户实现只依赖前者，永远看不到后者。</p>
 *
 * <h2>扩展不夺权的三道闸（对应 G7）</h2>
 * <ol>
 *   <li><b>类型</b>：SPI 返回值里没有 decision 类型（G7_1/G7_2，接口 + 全部实现类都扫）；</li>
 *   <li><b>入口</b>：全平台只有本包可以依赖 {@code com.orgauth.spi..}，
 *       而 SPI 的真实调用点被收在包私有的 {@link SpiContributionGateway} 里（G7_6/G7_7）；</li>
 *   <li><b>顺序</b>：调用必须经过 {@link PostIsolationGate}，它只能由 {@link IsolationGate}
 *       在隔离闸门放行之后产出，否则抛 {@link IllegalStateException}（G7_8，I5）。</li>
 * </ol>
 * <p>第 3 条要诚实说明边界：ArchUnit 无法断言"方法体内的调用顺序"。因此这里不靠规则，
 * 靠<b>类型 + 运行时断言 + 行为测试</b>（隔离拒绝时 SPI 实现一次都不会被调用）。</p>
 */
package com.orgauth.authz.spi;
