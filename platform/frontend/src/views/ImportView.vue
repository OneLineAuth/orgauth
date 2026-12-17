<script setup lang="ts">
/**
 * CSV 数据导入：组织 / 人员。
 *
 * 前端只做 CSV 解析与组织编码映射；校验、dry-run、事务提交都在后端。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  commitLegalImport,
  commitOrgImport,
  commitPersonImport,
  commitPositionImport,
  getOrgTree,
  listLegalEntities,
  listOrgImportBatches,
  listPersonImportBatches,
  listPositions,
  previewLegalImport,
  previewOrgImport,
  previewPersonImport,
  previewPositionImport,
  rollbackLegalImport,
  rollbackOrgImport,
  rollbackPersonImport,
  rollbackPositionImport
} from '@/api'
import type {
  ImportBatch,
  ImportResult,
  LegalEntityItem,
  LegalImportRow,
  OrgImportRow,
  OrgTreeNode,
  PersonImportRow,
  PositionImportRow,
  PositionItem
} from '@/types'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import { PERMISSIONS } from '@/auth/permissions'
import { formatDateTime } from '@/utils/datetime'

const auth = useAuthStore()
const orgStore = useOrgTreeStore()
const active = ref<'org' | 'person' | 'legal' | 'position'>('org')
const orgRows = ref<OrgImportRow[]>([])
const personRows = ref<PersonImportRow[]>([])
const legalRows = ref<LegalImportRow[]>([])
const positionRows = ref<PositionImportRow[]>([])
const orgResult = ref<ImportResult | null>(null)
const personResult = ref<ImportResult | null>(null)
const legalResult = ref<ImportResult | null>(null)
const positionResult = ref<ImportResult | null>(null)
const fileName = ref('')
const busy = ref(false)
const importError = ref('')
const orgNodes = ref<OrgTreeNode[]>([])
const fileInput = ref<HTMLInputElement | null>(null)
const orgBatches = ref<ImportBatch[]>([])
const personBatches = ref<ImportBatch[]>([])
const legalList = ref<LegalEntityItem[]>([])
const positionList = ref<PositionItem[]>([])

const canImport = computed(() => auth.can(PERMISSIONS.ORG_UPDATE))
const currentResult = computed(() => {
  if (active.value === 'org') return orgResult.value
  if (active.value === 'person') return personResult.value
  if (active.value === 'legal') return legalResult.value
  return positionResult.value
})
const importStep = computed(() => {
  if (!fileName.value) return 0
  const result = currentResult.value
  if (!result) return 1
  if (result.batch_id) return 3
  return 2
})
const orgMap = computed(() => new Map(orgNodes.value.map((n) => [n.org_code, n.org_unit_id])))
const batches = computed(() => {
  if (active.value === 'org') return orgBatches.value.filter((b) => b.batch_type === 'ORG')
  if (active.value === 'person') return personBatches.value
  if (active.value === 'legal') return orgBatches.value.filter((b) => b.batch_type === 'LEGAL')
  return orgBatches.value.filter((b) => b.batch_type === 'POSITION')
})
const hasBatchHistory = computed(() => true)

/**
 * 导入批次接口只有 limit（无 page/size 语义），因此一次取足够多、前端按 20 条/页本地分页。
 * 不改后端分页语义：翻页不产生新请求。
 */
const BATCH_PAGE_SIZE = ref(20)
const batchPage = ref(1)
const pagedBatches = computed(() => {
  const start = (batchPage.value - 1) * BATCH_PAGE_SIZE.value
  return batches.value.slice(start, start + BATCH_PAGE_SIZE.value)
})
watch(active, () => {
  batchPage.value = 1
})
watch(batches, () => {
  if (batchPage.value > 1 && (batchPage.value - 1) * BATCH_PAGE_SIZE.value >= batches.value.length) {
    batchPage.value = 1
  }
})
function onBatchPageSizeChange(size: number): void {
  BATCH_PAGE_SIZE.value = size
  batchPage.value = 1
}

function download(name: string, content: string): void {
  const blob = new Blob(['\ufeff' + content], { type: 'text/csv;charset=utf-8' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = name
  a.click()
  URL.revokeObjectURL(a.href)
}

/** 模板里的默认视图取后端配置的第一个启用视图，不再写死 ADMIN。 */
function defaultViewCode(): string {
  return orgStore.viewCode || orgStore.availableViews[0]?.value || ''
}

function downloadOrgTemplate(): void {
  const view = defaultViewCode()
  download(
    '部门导入模板.csv',
    `部门编码,部门名称,上级编码,部门类型,视图\nACME-RND,研发中心,ACME-HQ,实际部门,${view}\n`
  )
}

function downloadPersonTemplate(): void {
  download('人员导入模板.csv', '工号,姓名,部门编码,任职类型,岗位编码\nEMP-001,张三,ACME-RND,主职,POS-001\n')
}

function downloadLegalTemplate(): void {
  download('法人主体导入模板.csv', '公司名称,税号\n示例科技有限公司,91310000XXXXXXXXXX\n')
}

function downloadPositionTemplate(): void {
  download('岗位导入模板.csv', '岗位编码,岗位名称,部门编码,岗位序列\nPOS-001,研发经理,ACME-RND,TECH\n')
}

function downloadTemplate(): void {
  if (active.value === 'org') downloadOrgTemplate()
  else if (active.value === 'person') downloadPersonTemplate()
  else if (active.value === 'legal') downloadLegalTemplate()
  else downloadPositionTemplate()
}

/** 支持逗号、引号、CRLF 的简单 CSV 解析。 */
function parseCsv(text: string): string[][] {
  const rows: string[][] = []
  let row: string[] = []
  let cell = ''
  let quoted = false
  const s = text.replace(/^\uFEFF/, '')
  for (let i = 0; i < s.length; i++) {
    const c = s[i]
    if (quoted) {
      if (c === '"') {
        if (s[i + 1] === '"') { cell += '"'; i++ } else quoted = false
      } else cell += c
    } else if (c === '"') quoted = true
    else if (c === ',') { row.push(cell.trim()); cell = '' }
    else if (c === '\n') { row.push(cell.trim()); cell = ''; rows.push(row); row = [] }
    else if (c !== '\r') cell += c
  }
  if (cell.length || row.length) { row.push(cell.trim()); rows.push(row) }
  return rows.filter((r) => r.some((x) => x !== ''))
}

function pick(row: string[], headers: Record<string, number>, keys: string[]): string {
  for (const key of keys) {
    const idx = headers[key]
    if (idx !== undefined) return row[idx] ?? ''
  }
  return ''
}

function hasAny(headers: Record<string, number>, keys: string[]): boolean {
  return keys.some((k) => headers[k] !== undefined)
}

function natureValue(v: string): string {
  const map: Record<string, string> = { '实际部门': 'EMPLOYMENT', '虚拟团队': 'VIRTUAL', '混合部门': 'HYBRID' }
  return map[v] || v || 'EMPLOYMENT'
}

function assignmentValue(v: string): string {
  if (!v) return ''
  const map: Record<string, string> = { '主职': 'PRIMARY', '兼职': 'SECONDARY' }
  return map[v] || v
}

function normalizeHeader(h: string): string {
  return h.trim().toLowerCase().replace(/\s+/g, '')
}

async function ensureOrgs(): Promise<void> {
  if (orgNodes.value.length) return
  try {
    await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    if (!viewCode) {
      orgNodes.value = []
      return
    }
    orgNodes.value = (await getOrgTree({ view_code: viewCode })).nodes
  } catch {
    /* 人员导入需要组织映射；失败时由预览阶段提示 */
  }
}

async function onFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  fileName.value = file.name
  await orgStore.ensureView()
  const text = await file.text()
  const table = parseCsv(text)
  if (table.length < 2) {
    ElMessage.error('CSV 至少要有表头和一行数据')
    return
  }
  const headers: Record<string, number> = {}
  table[0].forEach((h, i) => { headers[normalizeHeader(h)] = i })
  // 中文模板表头 → 后端字段名，让 HR 不用记英文列名。
  const aliases: Record<string, string[]> = {
    org_code: ['部门编码', '组织编码'],
    org_name: ['部门名称', '组织名称'],
    parent_code: ['上级编码', '父级编码', '上级部门编码'],
    org_nature: ['部门类型', '组织性质'],
    view_code: ['视图'],
    party_code: ['工号', '人员编号'],
    name: ['姓名'],
    assignment_type: ['任职类型'],
    legal_name: ['公司名称', '法人名称'],
    tax_no: ['税号', '统一社会信用代码'],
    position_code: ['岗位编码'],
    position_name: ['岗位名称'],
    job_family: ['岗位序列']
  }
  for (const [canonical, names] of Object.entries(aliases)) {
    if (headers[canonical] !== undefined) continue
    const idx = names.map((n) => headers[n]).find((v) => v !== undefined)
    if (idx !== undefined) headers[canonical] = idx
  }
  if (active.value === 'org') {
    const required = ['org_code', 'org_name']
    if (!required.every((k) => headers[k] !== undefined)) {
      ElMessage.error('组织 CSV 需要 org_code、org_name 两列')
      return
    }
    orgRows.value = table.slice(1).map((r, i) => ({
      row_no: i + 2,
      org_code: pick(r, headers, ['org_code', '部门编码', '组织编码']),
      org_name: pick(r, headers, ['org_name', '部门名称', '组织名称']),
      parent_code: pick(r, headers, ['parent_code', '上级编码', '父级编码']),
      org_nature: pick(r, headers, ['org_nature', '组织性质']) || 'EMPLOYMENT',
      view_code: pick(r, headers, ['view_code', '视图']) || defaultViewCode()
    }))
    orgResult.value = null
  } else if (active.value === 'person') {
    const required = ['party_code', 'name']
    if (!required.every((k) => headers[k] !== undefined)) {
      ElMessage.error('人员 CSV 需要 party_code、name 两列')
      return
    }
    await ensureOrgs()
    personRows.value = table.slice(1).map((r, i) => ({
      row_no: i + 2,
      party_code: pick(r, headers, ['party_code', '人员编号', '工号']),
      name: pick(r, headers, ['name', '姓名']),
      org_unit_id: '',
      assignment_type: pick(r, headers, ['assignment_type', '任职类型']) || 'PRIMARY',
      // ADR-019 T3：人员导入的岗位列是「岗位编码」，后端按组织+编码解析 position_id；
      // 编码不存在/停用/跨组织时由后端给出行级提示并置空，不自动建岗位。
      position_code: pick(r, headers, ['position_code', '岗位编码'])
    }))
    // 保留 org_code 在本地做映射
    const orgCodeIdx = headers['org_code'] ?? headers['部门编码'] ?? headers['组织编码']
    if (orgCodeIdx !== undefined) {
      const missing: string[] = []
      personRows.value = personRows.value.map((row, i) => {
        const code = table[i + 1][orgCodeIdx] ?? ''
        const id = orgMap.value.get(code)
        if (code && !id) missing.push(code)
        return {
          ...row,
          org_unit_id: id ?? '',
          // 不填部门的人只建档案，不能带 PRIMARY 触发前端误判
          assignment_type: code && id ? row.assignment_type : ''
        }
      })
      if (missing.length) {
        importError.value = `以下部门编码不存在：${[...new Set(missing)].slice(0, 5).join('、')}。请先确认部门已存在，或先导入部门。`
      }
    }
    personResult.value = null
  } else if (active.value === 'legal') {
    if (!hasAny(headers, ['legal_name', '公司名称', '法人名称'])) {
      ElMessage.error('法人主体 CSV 需要 legal_name 列')
      return
    }
    legalRows.value = table.slice(1).map((r, i) => ({
      row_no: i + 2,
      legal_name: pick(r, headers, ['legal_name', '公司名称', '法人名称']),
      tax_no: pick(r, headers, ['tax_no', '税号', '统一社会信用代码'])
    }))
    legalResult.value = null
  } else {
    const required = ['position_code', 'position_name', 'org_code']
    if (!required.every((k) => headers[k] !== undefined)) {
      ElMessage.error('岗位 CSV 需要 position_code、position_name、org_code 三列')
      return
    }
    await ensureOrgs()
    positionRows.value = table.slice(1).map((r, i) => ({
      row_no: i + 2,
      position_code: pick(r, headers, ['position_code', '岗位编码']),
      position_name: pick(r, headers, ['position_name', '岗位名称']),
      org_code: pick(r, headers, ['org_code', '部门编码', '组织编码']),
      job_family: pick(r, headers, ['job_family', '岗位序列'])
    }))
    positionResult.value = null
  }
  const count = active.value === 'org' ? orgRows.value.length
    : active.value === 'person' ? personRows.value.length
      : active.value === 'legal' ? legalRows.value.length
        : positionRows.value.length
  // 兼容中文模板里的“实际部门/主职”等业务值。
  orgRows.value = orgRows.value.map((r) => ({ ...r, org_nature: natureValue(r.org_nature) }))
  personRows.value = personRows.value.map((r) => ({
    ...r, assignment_type: assignmentValue(r.assignment_type ?? '')
  }))
  ElMessage.success(`已读取 ${count} 行，下一步点「预检」检查数据`)
}

async function preview(): Promise<void> {
  busy.value = true
  try {
    if (active.value === 'org') {
      if (!orgRows.value.length) return
      orgResult.value = await previewOrgImport(orgRows.value)
    } else if (active.value === 'person') {
      if (!personRows.value.length) return
      if (personRows.value.some((r) => r.assignment_type && !r.org_unit_id)) {
        importError.value = '存在未知部门编码，请先检查 CSV 里的部门编码'
        return
      }
      personResult.value = await previewPersonImport(personRows.value)
    } else if (active.value === 'legal') {
      if (!legalRows.value.length) return
      legalResult.value = await previewLegalImport(legalRows.value)
    } else {
      if (!positionRows.value.length) return
      positionResult.value = await previewPositionImport(positionRows.value)
    }
    ElMessage.success('预检完成，请查看逐行结果')
  } catch (e) {
    importError.value = (e as Error).message || '预检失败'
  } finally {
    busy.value = false
  }
}

async function commit(): Promise<void> {
  const result = active.value === 'org' ? orgResult.value
    : active.value === 'person' ? personResult.value
      : active.value === 'legal' ? legalResult.value
        : positionResult.value
  if (!result || result.invalid > 0 || result.valid === 0) {
    ElMessage.warning('请先预检，且不能有错误行')
    return
  }
  try {
    await ElMessageBox.confirm(
      `本次将导入 ${result.total} 行，通过 ${result.valid} 行。导入是整批事务，任一行失败会整批回滚；确认继续吗？`,
      '确认导入',
      { type: 'warning', confirmButtonText: '确认导入', cancelButtonText: '再检查一下' }
    )
  } catch {
    return
  }
  busy.value = true
  try {
    let res: ImportResult
    if (active.value === 'org') {
      res = await commitOrgImport(orgRows.value, fileName.value)
      orgResult.value = res
    } else if (active.value === 'person') {
      res = await commitPersonImport(personRows.value, fileName.value)
      personResult.value = res
    } else if (active.value === 'legal') {
      res = await commitLegalImport(legalRows.value)
      legalResult.value = res
    } else {
      res = await commitPositionImport(positionRows.value)
      positionResult.value = res
    }
    if (hasBatchHistory.value) await loadBatches()
    await loadCatalogs()
    ElMessage.success(`导入完成：${res.valid} 行${res.batch_id ? `，批次 ${res.batch_id}` : ''}`)
  } catch (e) {
    ElMessage.error((e as Error).message || '导入失败，已整批回滚')
  } finally {
    busy.value = false
  }
}

async function loadBatches(): Promise<void> {
  try {
    orgBatches.value = await listOrgImportBatches(200)
    personBatches.value = await listPersonImportBatches(200)
  } catch {
    /* 历史加载失败不阻塞导入 */
  }
}

async function loadCatalogs(): Promise<void> {
  try {
    legalList.value = await listLegalEntities()
    positionList.value = await listPositions()
  } catch {
    /* 目录加载失败不阻塞导入 */
  }
}

async function rollback(batch: ImportBatch): Promise<void> {
  const isOrg = batch.batch_type === 'ORG'
  const isPerson = batch.batch_type === 'PERSON'
  const isLegal = batch.batch_type === 'LEGAL'
  try {
    await ElMessageBox.confirm(
      isOrg
        ? `确定回滚组织批次 ${batch.batch_id}？会删除本批次创建、且未被任职/子节点引用的组织。`
        : isPerson
          ? `确定回滚人员批次 ${batch.batch_id}？会对本批次人员执行离职（结束任职、停用档案），不硬删除。`
          : isLegal
            ? `确定回滚法人批次 ${batch.batch_id}？会删除未被组织引用的法人主体。`
            : `确定回滚岗位批次 ${batch.batch_id}？会删除未被任职引用的岗位。`,
      '回滚导入批次',
      { type: 'warning', confirmButtonText: '确认回滚', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  busy.value = true
  try {
    if (isOrg) await rollbackOrgImport(batch.batch_id)
    else if (isPerson) await rollbackPersonImport(batch.batch_id)
    else if (isLegal) await rollbackLegalImport(batch.batch_id)
    else await rollbackPositionImport(batch.batch_id)
    await loadBatches()
    await loadCatalogs()
    ElMessage.success('批次已回滚')
  } catch (e) {
    ElMessage.error((e as Error).message || '回滚失败')
  } finally {
    busy.value = false
  }
}

function statusText(status: string): string {
  return status === 'ROLLED_BACK' ? '已回滚' : '已提交'
}

function typeText(type: string): string {
  if (type === 'ORG') return '组织'
  if (type === 'PERSON') return '人员'
  if (type === 'LEGAL') return '法人'
  return '岗位'
}

function reset(): void {
  if (fileInput.value) fileInput.value.value = ''
  orgRows.value = []
  personRows.value = []
  legalRows.value = []
  positionRows.value = []
  orgResult.value = null
  personResult.value = null
  legalResult.value = null
  positionResult.value = null
  fileName.value = ''
  importError.value = ''
}

onMounted(async () => {
  await ensureOrgs()
  await loadBatches()
  await loadCatalogs()
})
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">批量导入</h1>
        <div class="page__desc">按向导完成：选类型 → 下载模板 → 上传 → 预检 → 确认导入</div>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        用 CSV 一次导入组织、人员、法人主体或岗位，适合初次建库和批量调整。
      </template>
      <template #concept>
        按四步走：选类型并下模板 → 上传文件 → 预检 → 确认导入；预检只检查，不写数据。
      </template>
      <template #caution>
        确认导入是整批事务，任一行失败整批回滚；组织/人员可按批次回滚，法人和岗位暂不生成批次历史。
      </template>
    </PageIntro>

    <div class="page__body">
      <div class="card import-card">
        <el-alert
          class="page__alert"
          type="info"
          :closable="false"
          show-icon
          title="按四步走；预检会逐行标出错误，确认后才写入"
          description="模板第一行不要改；组织先有上级部门，人员/岗位填部门编码。"
        />

        <el-steps :active="importStep" simple class="import-steps">
          <el-step title="选类型 / 下模板" />
          <el-step title="上传文件" />
          <el-step title="检查数据" />
          <el-step title="确认导入" />
        </el-steps>

        <el-alert
          v-if="importError"
          class="page__alert"
          type="error"
          :closable="false"
          show-icon
          :title="importError"
        />

        <el-tabs v-model="active" @tab-change="reset">
          <el-tab-pane label="组织导入" name="org" />
          <el-tab-pane label="人员导入" name="person" />
          <el-tab-pane label="法人主体" name="legal" />
          <el-tab-pane label="岗位" name="position" />
        </el-tabs>

        <div class="import-toolbar">
          <el-button size="small" @click="downloadTemplate">下载 CSV 模板</el-button>
          <el-button size="small" type="primary" @click="fileInput?.click()">选择 CSV</el-button>
          <input ref="fileInput" type="file" accept=".csv,text/csv" hidden @change="onFile" />
          <span class="import-file">{{ fileName || '未选择文件' }}</span>
          <span class="import-count" v-if="active === 'org' && orgRows.length">共 {{ orgRows.length }} 行</span>
          <span class="import-count" v-if="active === 'person' && personRows.length">共 {{ personRows.length }} 行</span>
          <span class="import-count" v-if="active === 'legal' && legalRows.length">共 {{ legalRows.length }} 行</span>
          <span class="import-count" v-if="active === 'position' && positionRows.length">共 {{ positionRows.length }} 行</span>
        </div>

        <div class="import-actions">
          <el-button size="small" :loading="busy" :disabled="!canImport" @click="preview">预检数据</el-button>
          <el-button
            size="small"
            type="primary"
            :loading="busy"
            :disabled="!canImport || !(active === 'org' ? !!orgResult : active === 'person' ? !!personResult : active === 'legal' ? !!legalResult : !!positionResult)"
            @click="commit"
          >
            确认导入
          </el-button>
          <el-button size="small" @click="reset">重置</el-button>
          <span v-if="!canImport" class="import-hint">没有批量导入权限</span>
        </div>

        <template v-if="active === 'org' && orgResult">
          <div class="import-summary">
            共 {{ orgResult.total }} 行，通过 {{ orgResult.valid }}，错误 {{ orgResult.invalid }}
            <span v-if="orgResult.batch_id" class="import-batch">批次 {{ orgResult.batch_id }}</span>
          </div>
          <table class="data-table">
            <thead><tr><th>行号</th><th>组织编码</th><th>状态</th><th>说明</th></tr></thead>
            <tbody>
              <tr v-for="r in orgResult.rows" :key="r.row_no">
                <td>{{ r.row_no }}</td>
                <td><code>{{ r.org_code }}</code></td>
                <td><span class="badge" :class="r.status === 'OK' ? 'badge--green' : 'badge--red'">{{ r.status }}</span></td>
                <td>{{ r.message || '通过' }}</td>
              </tr>
            </tbody>
          </table>
        </template>

        <template v-if="active === 'person' && personResult">
          <div class="import-summary">
            共 {{ personResult.total }} 行，通过 {{ personResult.valid }}，错误 {{ personResult.invalid }}
            <span v-if="personResult.batch_id" class="import-batch">批次 {{ personResult.batch_id }}</span>
          </div>
          <table class="data-table">
            <thead><tr><th>行号</th><th>人员编号</th><th>状态</th><th>说明</th></tr></thead>
            <tbody>
              <tr v-for="r in personResult.rows" :key="r.row_no">
                <td>{{ r.row_no }}</td>
                <td><code>{{ r.party_code }}</code></td>
                <td><span class="badge" :class="r.status === 'OK' ? 'badge--green' : 'badge--red'">{{ r.status }}</span></td>
                <td>{{ r.message || '通过' }}</td>
              </tr>
            </tbody>
          </table>
        </template>

        <template v-if="active === 'legal' && legalResult">
          <div class="import-summary">
            共 {{ legalResult.total }} 行，通过 {{ legalResult.valid }}，错误 {{ legalResult.invalid }}
          </div>
          <table class="data-table">
            <thead><tr><th>行号</th><th>公司名称</th><th>状态</th><th>说明</th></tr></thead>
            <tbody>
              <tr v-for="r in legalResult.rows" :key="r.row_no">
                <td>{{ r.row_no }}</td>
                <td>{{ r.legal_name }}</td>
                <td><span class="badge" :class="r.status === 'OK' ? 'badge--green' : 'badge--red'">{{ r.status }}</span></td>
                <td>{{ r.message || '通过' }}</td>
              </tr>
            </tbody>
          </table>
        </template>

        <template v-if="active === 'position' && positionResult">
          <div class="import-summary">
            共 {{ positionResult.total }} 行，通过 {{ positionResult.valid }}，错误 {{ positionResult.invalid }}
          </div>
          <table class="data-table">
            <thead><tr><th>行号</th><th>岗位编码</th><th>状态</th><th>说明</th></tr></thead>
            <tbody>
              <tr v-for="r in positionResult.rows" :key="r.row_no">
                <td>{{ r.row_no }}</td>
                <td><code>{{ r.position_code }}</code></td>
                <td><span class="badge" :class="r.status === 'OK' ? 'badge--green' : 'badge--red'">{{ r.status }}</span></td>
                <td>{{ r.message || '通过' }}</td>
              </tr>
            </tbody>
          </table>
        </template>

        <div v-if="active === 'legal'" class="import-history">
          <h3>现有法人主体</h3>
          <table class="data-table">
            <thead><tr><th>名称</th><th>税号</th><th>状态</th><th>创建时间</th></tr></thead>
            <tbody>
              <tr v-for="x in legalList" :key="x.legal_entity_id">
                <td>{{ x.legal_name }}</td>
                <td>{{ x.tax_no || '—' }}</td>
                <td>{{ x.is_active ? '启用' : '停用' }}</td>
                <td>{{ formatDateTime(x.created_at) }}</td>
              </tr>
              <tr v-if="!legalList.length">
                <td colspan="4">
                  <EmptyState
                    compact
                    title="还没有法人主体"
                    reason="还没有导入或维护法人主体。"
                    next="先切到「法人主体」页签，下载 CSV 模板并导入；模板只需公司名称和税号。"
                  />
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="active === 'position'" class="import-history">
          <h3>现有岗位</h3>
          <table class="data-table">
            <thead><tr><th>岗位编码</th><th>岗位名称</th><th>组织</th><th>序列</th><th>状态</th></tr></thead>
            <tbody>
              <tr v-for="x in positionList" :key="x.position_id">
                <td><code>{{ x.position_code }}</code></td>
                <td>{{ x.position_name }}</td>
                <td>{{ x.org_name || x.org_code || '—' }}</td>
                <td>{{ x.job_family || '—' }}</td>
                <td>{{ x.is_active ? '启用' : '停用' }}</td>
              </tr>
              <tr v-if="!positionList.length">
                <td colspan="5">
                  <EmptyState
                    compact
                    title="还没有岗位"
                    reason="还没有导入或维护岗位。"
                    next="先切到「岗位」页签，下载 CSV 模板并导入；岗位需要先有对应部门编码。"
                  />
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="hasBatchHistory" class="import-history">
          <h3>导入历史</h3>          <table class="data-table">
            <thead>
              <tr><th>时间</th><th>类型</th><th>文件</th><th>行数</th><th>状态</th><th>批次</th><th>操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="b in pagedBatches" :key="b.batch_id">
                <td>{{ formatDateTime(b.created_at) }}</td>
                <td>{{ typeText(b.batch_type) }}</td>
                <td>{{ b.file_name || '—' }}</td>
                <td>{{ b.valid_count }}/{{ b.total_count }}</td>
                <td>
                  <span class="badge" :class="b.status === 'ROLLED_BACK' ? 'badge--gray' : 'badge--green'">
                    {{ statusText(b.status) }}
                  </span>
                </td>
                <td><code>{{ b.batch_id }}</code></td>
                <td>
                  <el-button
                    size="small"
                    text
                    type="warning"
                    :disabled="busy || b.status === 'ROLLED_BACK'"
                    @click="rollback(b)"
                  >
                    回滚
                  </el-button>
                </td>
              </tr>
              <tr v-if="!batches.length">
                <td colspan="7">
                  <EmptyState
                    compact
                    title="还没有导入批次"
                    reason="还没有完成过一次导入，或当前类型的导入不生成批次历史。"
                    next="先按上方步骤完成一次导入；组织/人员导入会在这里出现，并支持按批次回滚。"
                  />
                </td>
              </tr>
            </tbody>
          </table>
          <PagerBar
            v-model:page="batchPage"
            :total="batches.length"
            :size="BATCH_PAGE_SIZE"
            @update:size="onBatchPageSizeChange"
          />
        </div>
        <div v-else class="import-history import-history--note">
          法人与岗位导入暂不生成批次历史；组织/人员导入支持批次历史与回滚。
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped lang="scss">
.import-card {
  padding: 16px;
}

.import-steps {
  margin: 4px 0 14px;
  background: #f8fafc;
  border: 1px solid #eef0f3;
  border-radius: 8px;
  padding: 8px 10px;
}

.import-toolbar,
.import-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 8px 0 12px;
}

.import-file {
  font-size: 12px;
  color: #6b7280;
}

.import-count {
  margin-left: auto;
  font-size: 12px;
  color: #6b7280;
}

.import-hint {
  font-size: 12px;
  color: #b45309;
}

.import-summary {
  margin: 12px 0 8px;
  font-size: 12px;
  color: #374151;
}

.import-batch {
  margin-left: 12px;
  color: #9ca3af;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}

.import-history {
  margin-top: 22px;
  padding-top: 14px;
  border-top: 1px solid #eef0f3;
}

.import-history h3 {
  margin: 0 0 8px;
  font-size: 13px;
  font-weight: 600;
  color: #374151;
}

.import-empty {
  text-align: center;
  color: #9ca3af;
  padding: 18px 0;
}

.import-history--note {
  font-size: 12px;
  color: #9ca3af;
}
</style>
