/**
 * 白标（v1.5 P2）
 *
 * 唯一来源：`GET /api/v1/system/branding`（免鉴权，登录页也能读）。
 * 字段名与后端 Branding record 一一对应，snake_case。
 *
 * 约定：任何字段为空/缺失时，前端必须回落到 DEFAULT_BRANDING——
 * 没配置白标的部署，界面必须与改造前完全一致。
 */
export interface Branding {
  product_name: string
  logo_url: string
  theme_primary: string
  login_title: string
  login_subtitle: string
  footer_text: string
  favicon_url: string
  /** 演示环境提示；空表示不显示（生产默认空） */
  demo_notice: string
}

/** 与后端 Branding.DEFAULT 逐字一致（改一处必须同步另一处，测试会兜底） */
export const DEFAULT_BRANDING: Branding = {
  product_name: '组织权限底座',
  logo_url: '',
  theme_primary: '#2563eb',
  login_title: '集团组织权限平台',
  login_subtitle: '请使用管理员分配的账号登录。',
  footer_text: '登录即表示同意内部系统使用规范',
  favicon_url: '',
  demo_notice: ''
}

/** 出厂产品名：页头据此决定是否显示 "OrgAuth 管理控制台" 副标（白标时不显示原厂名） */
export const DEFAULT_PRODUCT_NAME = DEFAULT_BRANDING.product_name
