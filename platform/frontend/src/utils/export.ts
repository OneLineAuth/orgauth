/**
 * 导出工具
 *
 * 现状：B3 §4.1 要求「导出 Excel」，但文档未定义导出接口，且不允许为骨架新增依赖。
 * 方案：先落 CSV + UTF-8 BOM（Excel 直接双击可正常显示中文），字段口径与预览面板一致。
 * 待办：正式交付前改为后端导出（大数据量、格式统一）或引入 exceljs，
 *       见 docs/原型差距与设计补齐清单.md G-09。
 */

export interface ExportColumn<T> {
  key: keyof T | string
  label: string
  /** 单元格取值；不传则直接取 row[key] */
  getter?: (row: T) => string | number | boolean | null | undefined
}

function escapeCell(v: unknown): string {
  if (v === null || v === undefined) return ''
  const s = String(v)
  // 含逗号/引号/换行 → 整体加引号并转义内部引号（RFC 4180）
  if (/[",\r\n]/.test(s)) return `"${s.replace(/"/g, '""')}"`
  return s
}

export function toCsv<T>(rows: T[], columns: ExportColumn<T>[]): string {
  const header = columns.map((c) => escapeCell(c.label)).join(',')
  const body = rows.map((row) =>
    columns
      .map((c) => escapeCell(c.getter ? c.getter(row) : (row as Record<string, unknown>)[c.key as string]))
      .join(',')
  )
  return [header, ...body].join('\r\n')
}

export function downloadCsv<T>(filename: string, rows: T[], columns: ExportColumn<T>[]): void {
  const csv = toCsv(rows, columns)
  // BOM 必须有，否则 Excel 打开中文是乱码
  const blob = new Blob(['\uFEFF', csv], { type: 'text/csv;charset=utf-8;' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename.endsWith('.csv') ? filename : `${filename}.csv`
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

/** 文件名安全化：去掉路径分隔符与时间轴字符 */
export function safeFileName(name: string): string {
  return name.replace(/[\\/:*?"<>|\s]+/g, '_').slice(0, 120)
}
