/**
 * 白标运行时工具（v1.5 P2）
 *
 * 三件事：
 *  1. mergeBranding：把接口返回值与OrgAuth默认值逐字段合并，空值绝不覆盖默认值；
 *  2. applyTheme：把主色写进 Element Plus 的 CSS 变量（含 light-3/5/7/8/9、dark-2）；
 *  3. applyFavicon：有 favicon_url 才动 <link rel="icon">，否则保持浏览器默认。
 *
 * 不引入新依赖：色值混算用十几行纯函数完成，Element Plus 的变量名是公开约定。
 */
import {
  DEFAULT_BRANDING,
  DEFAULT_PRODUCT_NAME,
  type Branding
} from '@/types'

const THEME_PATTERN = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/

/** 接口字段 → 默认字段：空串/null 一律回落默认，避免白标配置漏项导致空白 */
export function mergeBranding(input: Partial<Branding> | null | undefined): Branding {
  const pick = (value: unknown, fallback: string): string => {
    if (typeof value !== 'string') return fallback
    const trimmed = value.trim()
    return trimmed === '' ? fallback : trimmed
  }
  const theme = pick(input?.theme_primary, DEFAULT_BRANDING.theme_primary)
  return {
    product_name: pick(input?.product_name, DEFAULT_BRANDING.product_name),
    logo_url: pick(input?.logo_url, DEFAULT_BRANDING.logo_url),
    theme_primary: THEME_PATTERN.test(theme) ? theme : DEFAULT_BRANDING.theme_primary,
    login_title: pick(input?.login_title, DEFAULT_BRANDING.login_title),
    login_subtitle: pick(input?.login_subtitle, DEFAULT_BRANDING.login_subtitle),
    footer_text: pick(input?.footer_text, DEFAULT_BRANDING.footer_text),
    favicon_url: pick(input?.favicon_url, DEFAULT_BRANDING.favicon_url),
    demo_notice: pick(input?.demo_notice, DEFAULT_BRANDING.demo_notice)
  }
}

/** 出厂产品名不显示原厂 "OrgAuth" 副标；白标后也不再出现默认产品名 */
export function isDefaultProductName(name: string): boolean {
  return name === DEFAULT_PRODUCT_NAME
}

type Rgb = [number, number, number]

function parseHex(hex: string): Rgb | null {
  const raw = hex.replace('#', '')
  const expand = (s: string): number => parseInt(s.length === 1 ? s + s : s, 16)
  if (raw.length === 3 || raw.length === 4) {
    return [expand(raw[0]), expand(raw[1]), expand(raw[2])]
  }
  if (raw.length === 6 || raw.length === 8) {
    return [expand(raw.slice(0, 2)), expand(raw.slice(2, 4)), expand(raw.slice(4, 6))]
  }
  return null
}

function toHex(rgb: Rgb): string {
  return '#' + rgb.map((v) => Math.round(v).toString(16).padStart(2, '0')).join('')
}

/** 把 color 往 target 混 weight（0=color，1=target） */
function mix(color: string, target: Rgb, weight: number): string {
  const base = parseHex(color)
  if (!base) return color
  const channel = (i: number): number => base[i] * (1 - weight) + target[i] * weight
  return toHex([channel(0), channel(1), channel(2)])
}

const WHITE: Rgb = [255, 255, 255]
const BLACK: Rgb = [0, 0, 0]

/**
 * 主色落到 CSS 变量：Element Plus 的按钮/链接/选中态、以及平台自己的 `--orgauth-color-primary`。
 * 只改 :root，不碰任何组件内部类名——白标不应该靠覆盖组件样式实现。
 */
export function applyTheme(primary: string, root: HTMLElement | null = document.documentElement): void {
  if (!root) return
  const color = THEME_PATTERN.test(primary) ? primary : DEFAULT_BRANDING.theme_primary
  root.style.setProperty('--el-color-primary', color)
  root.style.setProperty('--el-color-primary-light-3', mix(color, WHITE, 0.3))
  root.style.setProperty('--el-color-primary-light-5', mix(color, WHITE, 0.5))
  root.style.setProperty('--el-color-primary-light-7', mix(color, WHITE, 0.7))
  root.style.setProperty('--el-color-primary-light-8', mix(color, WHITE, 0.8))
  root.style.setProperty('--el-color-primary-light-9', mix(color, WHITE, 0.9))
  root.style.setProperty('--el-color-primary-dark-2', mix(color, BLACK, 0.2))
  // 平台自有变量：scoped 样式里用 var() 即可跟随白标
  root.style.setProperty('--orgauth-color-primary', color)
  root.style.setProperty('--orgauth-color-primary-bg', mix(color, WHITE, 0.9))
}

/** 有 favicon_url 才写 <link rel="icon">；没有则保持现状（与改造前一致） */
export function applyFavicon(url: string, doc: Document = document): void {
  if (!url) return
  let link = doc.querySelector<HTMLLinkElement>('link[rel="icon"]')
  if (!link) {
    link = doc.createElement('link')
    link.rel = 'icon'
    doc.head.appendChild(link)
  }
  link.href = url
}

/** 页面标题统一格式：`页面名 · 产品名`；产品名由白标决定 */
export function pageTitle(page: string | undefined, productName: string): string {
  return page ? `${page} · ${productName}` : defaultDocumentTitle(productName)
}

/** 无页面名的标题：出厂时 `产品名 OrgAuth`，白标后只显示产品名 */
export function defaultDocumentTitle(productName: string): string {
  return isDefaultProductName(productName) ? `${productName} OrgAuth` : productName
}
