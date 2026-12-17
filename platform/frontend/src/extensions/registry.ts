/**
 * 扩展注册表（v1.5 P3，构建期合并）
 *
 * `import.meta.glob('./*\u002Findex.ts', { eager: true })` 在构建期把所有
 * `src/extensions/<id>/index.ts` 打进主包——**不做运行时远程组件**，
 * 因此不存在 CSP/版本漂移风险。删掉扩展目录后 glob 匹配为空，
 * 产物行为回到无扩展状态（已实测）。
 *
 * 扩展模块的 default 导出必须是 ExtensionDefinition。注册表只认四个白名单键，
 * 其它键直接忽略——扩展无法借此注入全局组件、改路由或改 DOM。
 */
import type { Component } from 'vue'
import {
  SLOT_NAMES,
  type DetailTabContribution,
  type ExtensionDefinition,
  type FieldRendererContribution,
  type ListActionContribution,
  type SlotName
} from './types'

interface ExtensionModule {
  default?: ExtensionDefinition
}

const modules = import.meta.glob<ExtensionModule>('./*/index.ts', { eager: true })

/**
 * 示例扩展默认不注册：它只用于给 ISV 演示二开，不应出现在客户演示环境。
 * 设 `VITE_ENABLE_DEMO_EXTENSION=true`（构建期生效）后才加载 demo 扩展的四个插槽。
 */
const DEMO_EXTENSION_IDS = new Set(['demo'])
const demoExtensionEnabled = import.meta.env.VITE_ENABLE_DEMO_EXTENSION === 'true'

const definitions: ExtensionDefinition[] = []
const navItems: Component[] = []
const listActions: ListActionContribution[] = []
const detailTabs: DetailTabContribution[] = []
const fieldRenderers: FieldRendererContribution[] = []

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null
}

function isComponent(value: unknown): value is Component {
  // SFC 编译产物是对象；函数式组件是函数。两者都接受，null/字符串一律拒绝。
  return typeof value === 'function' || (isObject(value) && !Array.isArray(value))
}

function register(definition: ExtensionDefinition): void {
  if (!isObject(definition) || typeof definition.id !== 'string' || definition.id.trim() === '') {
    warn('扩展缺少 id，已忽略')
    return
  }
  if (definitions.some((item) => item.id === definition.id)) {
    warn(`扩展 id 重复：${definition.id}，后注册者已忽略`)
    return
  }

  for (const key of Object.keys(definition)) {
    if (key === 'id') continue
    if (!SLOT_NAMES.includes(key as SlotName)) {
      warn(`扩展 ${definition.id} 试图使用白名单之外的插槽 "${key}"，已忽略`)
    }
  }

  const navs = definition['nav.items']
  if (navs !== undefined) {
    if (!Array.isArray(navs)) {
      warn(`扩展 ${definition.id} 的 nav.items 必须是组件数组`)
    } else {
      for (const nav of navs) {
        if (isComponent(nav)) navItems.push(nav)
        else warn(`扩展 ${definition.id} 的 nav.items 含非法组件，已忽略`)
      }
    }
  }

  const actions = definition['list.actions']
  if (actions !== undefined) {
    if (!Array.isArray(actions)) {
      warn(`扩展 ${definition.id} 的 list.actions 必须是数组`)
    } else {
      for (const action of actions) {
        if (isObject(action) && typeof action.page === 'string' && isComponent(action.component)) {
          listActions.push({ page: action.page, component: action.component })
        } else {
          warn(`扩展 ${definition.id} 的 list.actions 项缺少 page/component，已忽略`)
        }
      }
    }
  }

  const tabs = definition['detail.tabs']
  if (tabs !== undefined) {
    if (!Array.isArray(tabs)) {
      warn(`扩展 ${definition.id} 的 detail.tabs 必须是数组`)
    } else {
      for (const tab of tabs) {
        if (isObject(tab)
          && typeof tab.page === 'string'
          && typeof tab.id === 'string'
          && typeof tab.label === 'string'
          && isComponent(tab.component)) {
          detailTabs.push({
            page: tab.page,
            id: tab.id,
            label: tab.label,
            component: tab.component,
            order: typeof tab.order === 'number' ? tab.order : 100
          })
        } else {
          warn(`扩展 ${definition.id} 的 detail.tabs 项字段不完整，已忽略`)
        }
      }
    }
  }

  const renderers = definition['field.renderer']
  if (renderers !== undefined) {
    if (!Array.isArray(renderers)) {
      warn(`扩展 ${definition.id} 的 field.renderer 必须是数组`)
    } else {
      for (const renderer of renderers) {
        if (isObject(renderer)
          && typeof renderer.page === 'string'
          && typeof renderer.field === 'string'
          && isComponent(renderer.component)) {
          fieldRenderers.push({
            page: renderer.page,
            field: renderer.field,
            component: renderer.component
          })
        } else {
          warn(`扩展 ${definition.id} 的 field.renderer 项字段不完整，已忽略`)
        }
      }
    }
  }

  definitions.push({ ...definition })
}

function warn(message: string): void {
  if (import.meta.env.DEV) {
    // eslint-disable-next-line no-console
    console.warn(`[extensions] ${message}`)
  }
}

for (const path of Object.keys(modules).sort()) {
  const module = modules[path]
  if (!module || !isObject(module.default)) {
    warn(`${path} 没有 default 导出的扩展定义，已忽略`)
    continue
  }
  if (!demoExtensionEnabled && DEMO_EXTENSION_IDS.has(module.default.id)) {
    // 默认关闭时不注册，也不打 warning：这是预期状态，不是配置错误。
    continue
  }
  register(module.default)
}

sortTabs()

/** 页签排序：order 升序，同 order 保持注册顺序 */
function sortTabs(): void {
  detailTabs.sort((a, b) => (a.order ?? 100) - (b.order ?? 100))
}

export function registeredExtensions(): readonly ExtensionDefinition[] {
  return definitions
}

export function navItemComponents(): readonly Component[] {
  return navItems
}

export function listActionComponents(page: string): readonly Component[] {
  return listActions.filter((action) => action.page === page).map((action) => action.component)
}

export function detailTabContributions(page: string): readonly DetailTabContribution[] {
  return detailTabs.filter((tab) => tab.page === page)
}

export function fieldRendererComponent(page: string, field: string): Component | undefined {
  return fieldRenderers.find((item) => item.page === page && item.field === field)?.component
}
