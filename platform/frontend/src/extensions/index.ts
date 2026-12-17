/**
 * 前端扩展点出口（v1.5 P3）
 *
 * 扩展作者只需要在自己的目录里写 `index.ts`；平台侧统一从这里取插槽内容。
 */
export { default as ExtensionSlot } from './ExtensionSlot.vue'
export {
  detailTabContributions,
  fieldRendererComponent,
  listActionComponents,
  navItemComponents,
  registeredExtensions
} from './registry'
export type {
  DetailTabContribution,
  ExtensionDefinition,
  FieldRendererContribution,
  ListActionContribution,
  SlotName
} from './types'
export { SLOT_NAMES } from './types'
