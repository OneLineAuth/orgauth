/**
 * 前端扩展点类型（v1.5 P3）
 *
 * 只允许扩展往白名单插槽注入组件，不能改 DOM、不能改路由、不能注册全局组件。
 * 插槽固定四个，名字就是协议：
 *
 *  - `nav.items`      ：顶部导航项追加（渲染进 <nav>）
 *  - `list.actions`   ：列表操作区按钮（渲染进 .page__actions）
 *  - `detail.tabs`    ：详情页签（平台渲染页签按钮 + 内容面板）
 *  - `field.renderer` ：字段自定义渲染器（按 page.field 覆盖单元格渲染）
 *
 * 白名单之外的自定义键在注册表里会被忽略并告警——这是"只能注入、不能接管"的落点。
 */
import type { Component } from 'vue'

export const SLOT_NAMES = ['nav.items', 'list.actions', 'detail.tabs', 'field.renderer'] as const

export type SlotName = (typeof SLOT_NAMES)[number]

/** 列表按钮只能挂在某个页面下，平台决定插进哪个页面的操作区 */
export interface ListActionContribution {
  page: string
  component: Component
}

/** 详情页签由平台渲染按钮，扩展只提供标题与内容组件 */
export interface DetailTabContribution {
  page: string
  /** 页签唯一 id（同一页面内不得重复） */
  id: string
  label: string
  component: Component
  /** 越小越靠前；相同值按注册顺序 */
  order?: number
}

/** 字段渲染器：page + field 命中时替换平台默认单元格 */
export interface FieldRendererContribution {
  page: string
  field: string
  component: Component
}

/**
 * 一个扩展包（`src/extensions/<id>/index.ts` 的 default 导出）。
 *
 * `id` 必填且唯一；其余键都是白名单插槽，空表示不贡献。
 */
export interface ExtensionDefinition {
  id: string
  'nav.items'?: Component[]
  'list.actions'?: ListActionContribution[]
  'detail.tabs'?: DetailTabContribution[]
  'field.renderer'?: FieldRendererContribution[]
}
