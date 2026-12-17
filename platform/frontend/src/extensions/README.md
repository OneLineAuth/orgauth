/**
 * 前端扩展点（v1.5 P3）— 扩展作者看这一份就够
 *
 * ## 怎么加一个扩展
 *
 * 1. 新建目录 `src/extensions/<扩展 id>/`
 * 2. 写 `index.ts`，default 导出一个 `ExtensionDefinition`
 * 3. 构建期自动合并（`import.meta.glob('./*\u002Findex.ts', { eager: true })`），
 *    不需要在任何地方 import 它、不需要改路由、不需要改平台源码
 *
 * ```ts
 * import type { ExtensionDefinition } from '../types'
 * import MyListButton from './MyListButton.vue'
 *
 * const ext: ExtensionDefinition = {
 *   id: 'my-isv',                       // 必填、唯一
 *   'list.actions': [{ page: 'role', component: MyListButton }]
 * }
 * export default ext
 * ```
 *
 * ## 四个白名单插槽（固定，不增不减）
 *
 * | 插槽 | 位置 | 贡献形态 |
 * |:--|:--|:--|
 * | `nav.items` | 顶部导航 `<nav>` 内 | `Component[]` |
 * | `list.actions` | 列表页 `.page__actions` | `{ page, component }[]` |
 * | `detail.tabs` | 详情页页签（平台画按钮） | `{ page, id, label, component, order? }[]` |
 * | `field.renderer` | 指定 `page.field` 的单元格 | `{ page, field, component }[]` |
 *
 * 白名单之外的键会被注册表忽略（开发态 `console.warn`）；扩展拿到的是平台
 * 通过 `slotProps` 显式传入的数据，**不能**改 DOM、路由、全局组件或其它页面的结构。
 *
 * ## 约束
 *
 * - 构建期合并，**不做运行时远程组件**（CSP / 版本漂移风险）。
 * - 删掉整个扩展目录后重新构建，产物行为回到原样。
 * - 不引入新依赖：扩展组件只能用平台已有的 Vue / Element Plus / 类型。
 *
 * ## 示例扩展默认隐藏
 *
 * `src/extensions/demo/` 仅用于给 ISV 演示二开，默认不注册（客户演示环境不会出现
 * 「扩展入口」）。需要演示时设 `VITE_ENABLE_DEMO_EXTENSION=true` 后重启/构建前端。
 */
export {}
