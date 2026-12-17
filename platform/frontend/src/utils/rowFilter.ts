/**
 * 行级过滤（row_filters）展示与判定
 *
 * ADR-015 D8 / ADR-016 D6：op 是**白名单**，不是开放字符串。
 * 前端同样要 fail-closed：未知 op 一律显示「未知范围（已按拒绝处理）」并标红，
 * **绝不能**降级成 `ALL` 展示——那会把"不认识的范围"显示成"全部可见"，
 * 是权限界面上最危险的一种静默放大。
 */
import type { RowFilter, RowFilterOp } from '@/types'

/** 契约认可的 op 白名单（新增 op 必须同时在此登记，否则按未知处理） */
const KNOWN_ROW_FILTER_OPS: readonly RowFilterOp[] = [
  'ALL',
  'IN',
  'UNDER',
  'EQ',
  'ISOLATION',
  'COLLECTION'
]

/** 未知 op 的统一文案：不猜测语义，直接说明已按拒绝处理 */
export const UNKNOWN_ROW_FILTER_LABEL = '未知范围（已按拒绝处理）'

/** op 是否在契约白名单内（后端未来新增 op 时前端会先落入"未知"分支） */
export function isKnownRowFilterOp(op: string): op is RowFilterOp {
  return (KNOWN_ROW_FILTER_OPS as readonly string[]).includes(op)
}

/** 集合 op 的 value 形如 `<collection_id>@<version>`；缺失时也要显式说明，不能显示成空 */
function collectionRefOf(filter: RowFilter): string {
  const value = typeof filter.value === 'string' ? filter.value.trim() : ''
  return value || '（缺少 id@version）'
}

/**
 * 表格「规则」列的展示文案。
 * COLLECTION 显示为「集合 · <collection_id>@<version>」。
 */
export function rowFilterOpLabel(filter: RowFilter): string {
  const op = String(filter.op)
  if (!isKnownRowFilterOp(op)) return UNKNOWN_ROW_FILTER_LABEL

  switch (op) {
    case 'ALL':
      return '全部可见'
    case 'IN':
      return '指定组织集合'
    case 'UNDER':
      return '包含下级'
    case 'EQ':
      return '精确匹配'
    case 'ISOLATION':
      return '隔离范围内'
    case 'COLLECTION':
      return `集合 · ${collectionRefOf(filter)}`
    default:
      return UNKNOWN_ROW_FILTER_LABEL
  }
}

/**
 * 表格「说明」列的人话解释。
 * 未知 op 的说明必须点明"不做任何放行"，避免被读成"没有限制"。
 */
export function rowFilterOpMeaning(filter: RowFilter): string {
  const op = String(filter.op)
  if (!isKnownRowFilterOp(op)) return '无法识别该范围类型，已按拒绝处理，不做任何放行'

  switch (op) {
    case 'ALL':
      return '无行级限制（仅在显式返回 ALL 时成立）'
    case 'IN':
      return '仅指定组织集合内的数据'
    case 'UNDER':
      return '该组织及全部下级'
    case 'EQ':
      return '字段精确匹配'
    case 'ISOLATION':
      return '仅隔离单元内可见'
    case 'COLLECTION':
      return '集合成员；按主体可见单元过滤后生效，空集 ≠ 不过滤'
    default:
      return '无法识别该范围类型，已按拒绝处理，不做任何放行'
  }
}

/** 响应里是否含无法识别的 op（用于给汇总加"已按拒绝处理"提示） */
export function hasUnknownRowFilterOp(filters: RowFilter[] | null | undefined): boolean {
  return (filters ?? []).some((f) => !isKnownRowFilterOp(String(f.op)))
}
