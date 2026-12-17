/**
 * 前端配置包（v1.5 P3 档 1）
 *
 * 唯一来源：`GET /api/v1/system/ui-config`（纯展示元数据，免鉴权）。
 * 字段标签、列表列显隐、字典项都由后端返回；前端只做渲染。
 *
 * 缺省约定：后端没返回的 page/field/column 一律回落内置默认值，
 * 保证"没配置时界面与现在完全一致"。
 */
export interface UiDictItem {
  value: string
  label: string
}

export interface UiPageConfig {
  /** 字段标签：role_code -> 角色编码 */
  fields: Record<string, string>
  /** 列表列显隐：role_code -> true */
  list_columns: Record<string, boolean>
  /** 字典项：role_scope_type -> [{value,label}] */
  dicts: Record<string, UiDictItem[]>
}

export interface UiConfig {
  pages: Record<string, UiPageConfig>
  /**
   * 功能开关（部署级）。未出现 = 按调用方给的默认值。
   * 当前使用：bulk_import_enabled（批量导入，默认关闭）。
   */
  features?: Record<string, boolean>
}

export const EMPTY_UI_CONFIG: UiConfig = { pages: {}, features: {} }
