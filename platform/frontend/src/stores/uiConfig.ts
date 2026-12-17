/**
 * 前端配置包 Store（v1.5 P3 档 1：配置驱动）
 *
 * 字段标签、列表列显隐、字典项来自 `/api/v1/system/ui-config`。
 * 视图只调用 fieldLabel / columnVisible / dict / dictLabel，不再硬编码中文。
 *
 * 后端没返回的 page/field 一律回落调用方传入的 fallback（通常是改造前的原文案），
 * 因此"后端没配置"与"改造前"在视觉上完全等价。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { getUiConfig } from '@/api/system'
import { EMPTY_UI_CONFIG, type UiConfig, type UiDictItem, type UiPageConfig } from '@/types'

const EMPTY_PAGE: UiPageConfig = { fields: {}, list_columns: {}, dicts: {} }

export const useUiConfigStore = defineStore('uiConfig', () => {
  const config = ref<UiConfig>({ ...EMPTY_UI_CONFIG })
  const loaded = ref(false)
  const error = ref('')

  const pages = computed(() => config.value.pages ?? {})

  function page(pageKey: string): UiPageConfig {
    return pages.value[pageKey] ?? EMPTY_PAGE
  }

  /** 字段标签；配置缺失时用调用方给的原文案，保证"没配置=改造前" */
  function fieldLabel(pageKey: string, field: string, fallback: string): string {
    const label = page(pageKey).fields?.[field]
    return label && label.trim() !== '' ? label : fallback
  }

  /** 列表列显隐；未配置视为显示 */
  function columnVisible(pageKey: string, column: string): boolean {
    const visible = page(pageKey).list_columns?.[column]
    return visible === undefined ? true : visible === true
  }

  function dict(pageKey: string, dictName: string): UiDictItem[] {
    return page(pageKey).dicts?.[dictName] ?? []
  }

  function dictLabel(pageKey: string, dictName: string, value: string, fallback: string): string {
    return dict(pageKey, dictName).find((item) => item.value === value)?.label ?? fallback
  }

  /**
   * 功能开关。缺省（后端版本较旧 / 未配置）必须回落到调用方默认值；
   * 批量导入的默认值是 false —— 宁可入口不出现，也不能在稳定性未验证时被误开。
   */
  function featureEnabled(name: string, fallback = false): boolean {
    const value = config.value.features?.[name]
    return typeof value === 'boolean' ? value : fallback
  }

  /** 批量导入开关（唯一读取点，页面/路由不要各写一套 key） */
  const bulkImportEnabled = computed(() => featureEnabled('bulk_import_enabled', false))

  async function load(force = false): Promise<void> {
    if (loaded.value && !force) return
    try {
      const remote = await getUiConfig()
      config.value = remote && typeof remote === 'object' ? remote : { ...EMPTY_UI_CONFIG }
      error.value = ''
    } catch (e) {
      config.value = { ...EMPTY_UI_CONFIG }
      error.value = (e as Error).message || '前端配置包加载失败'
    } finally {
      loaded.value = true
    }
  }

  return {
    config,
    loaded,
    error,
    pages,
    load,
    page,
    fieldLabel,
    columnVisible,
    dict,
    dictLabel,
    featureEnabled,
    bulkImportEnabled
  }
})
