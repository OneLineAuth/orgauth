/**
 * 资源目录（V1.0 在线注册）
 *
 * 契约字段（响应全局 SNAKE_CASE）：
 *  - 列表元素：resource_code / resource_name / action_count / permission_count / is_active
 *  - 注册入参：resource_code / resource_name / actions[{ code, name }]
 *  - 追加动作入参：actions[{ code, name }]
 *
 * 资源编码与动作编码在后端统一收口为一条正则：^[a-z][a-z0-9_]*$。
 */

/** 动作：code 拼进权限码（resource_code:action），name 是展示用中文名 */
export interface ResourceAction {
  code: string
  name: string
}

/** 资源列表行 */
export interface ResourceListItem {
  resource_code: string
  resource_name: string
  /** action_list 长度 */
  action_count: number
  /** 已生成的 permission 行数 */
  permission_count: number
  is_active: boolean
}

/** GET /api/v1/resources 的 data（分页参数 page/size 兼容缺省） */
export interface ResourceListResult {
  items: ResourceListItem[]
  total: number
  page?: number
  size?: number
}

/** POST /api/v1/resources 入参 */
export interface ResourceCreatePayload {
  resource_code: string
  resource_name: string
  actions: ResourceAction[]
}

/** POST /api/v1/resources/{resourceCode}/actions 入参 */
export interface ResourceActionsPayload {
  actions: ResourceAction[]
}

export interface ResourceCreateResult {
  resource_code: string
  resource_name: string
  actions: string[]
  permission_count: number
}

export interface ResourceActionsResult {
  resource_code: string
  appended_actions: string[]
  action_count: number
}

/** DELETE /api/v1/resources/{resourceCode}（软删）；already_disabled=true 表示幂等命中 */
export interface ResourceDeleteResult {
  resource_code: string
  is_active: boolean
  already_disabled: boolean
}

/** 资源详情里的单个动作（只读；权限码由后端拼好） */
export interface ResourceActionItem {
  action_code: string
  action_name: string | null
  permission_code: string
  /** permission.is_active；历史脏数据缺权限行时为 false */
  enabled: boolean
}

/** GET /api/v1/resources/{resourceCode}/actions：动作清单，不含任何编辑能力 */
export interface ResourceDetail {
  resource_code: string
  resource_name: string
  is_active: boolean
  actions: ResourceActionItem[]
}
