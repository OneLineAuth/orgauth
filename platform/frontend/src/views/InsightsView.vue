<script setup lang="ts">
/**
 * 组织与权限概览 + 权限体检。
 *
 * 数据来自现有组织/变更接口 + authz 只读汇总；不新增写路径。
 */
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  getOrgTree,
  getPermissionHealth,
  listChanges,
  listPersonsPage,
  listStaleChanges
} from '@/api'
import type {
  ChangeEventRowProvisional,
  ChangeStaleItem,
  OrgTreeNode,
  PermissionHealth,
  PersonRow
} from '@/types'
import { CHANGE_STATUS_LABEL, CHANGE_TYPE_LABEL } from '@/types'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'
import { formatDate, formatDateTime } from '@/utils/datetime'
import { downloadCsv, safeFileName, type ExportColumn } from '@/utils/export'

const auth = useAuthStore()
const orgStore = useOrgTreeStore()

const loading = ref(false)
const error = ref<string | null>(null)
const activeTab = ref<'org' | 'health'>('org')
const orgs = ref<OrgTreeNode[]>([])
const people = ref<PersonRow[]>([])
/** 人员总数来自分页响应的 total（不是当前页条数） */
const peopleTotal = ref(0)
const changes = ref<ChangeEventRowProvisional[]>([])
const stale = ref<ChangeStaleItem[]>([])
const health = ref<PermissionHealth | null>(null)

/** 报告页脚：生成时间在每次加载报告时刷新，打印/导出保持同一时点 */
const generatedAt = ref('')

/** 生成人：当前登录人（/auth/me） */
const reporterName = computed(() => auth.displayName || '未提供')

const month = new Date().toISOString().slice(0, 7)

const stats = computed(() => {
  const counts: Record<string, number> = {}
  for (const c of changes.value) counts[c.status] = (counts[c.status] ?? 0) + 1
  return {
    pending: counts.PENDING ?? 0,
    effective: counts.EFFECTIVE ?? 0,
    failed: counts.FAILED ?? 0,
    thisMonth: changes.value.filter((c) => (c.effect_date ?? '').startsWith(month)).length
  }
})

const riskCount = computed(() =>
  (health.value?.orphaned_policies.length ?? 0)
  + (health.value?.all_scope_roles.length ?? 0)
  + stale.value.length
)

const recentChanges = computed(() => changes.value.slice(0, 8))

function statusText(s: string): string {
  return (CHANGE_STATUS_LABEL as Record<string, string>)[s] ?? s
}

function typeText(t: string): string {
  return (CHANGE_TYPE_LABEL as Record<string, string>)[t] ?? t
}

async function load(): Promise<void> {
  loading.value = true
  error.value = null
  try {
    await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    const [tree, personsPage, page, staleItems, report] = await Promise.all([
      viewCode ? getOrgTree({ view_code: viewCode }) : Promise.resolve(null),
      // 只取 1 条拿 total：看板只需要"人员总数"，不拉全量
      listPersonsPage({ page: 1, size: 1 }),
      listChanges({ page: 1, size: 100 }),
      listStaleChanges(24),
      getPermissionHealth()
    ])
    orgs.value = tree?.nodes ?? []
    people.value = personsPage.items ?? []
    peopleTotal.value = Number(personsPage.total) || 0
    changes.value = page.items
    stale.value = staleItems
    health.value = report
    generatedAt.value = formatDateTime(new Date().toISOString())
  } catch (e) {
    error.value = (e as Error).message || '加载看板失败'
    ElMessage.error(error.value)
  } finally {
    loading.value = false
  }
}

function printReport(): void {
  window.print()
}

/** CSV 行：一行一个可核对的指标/对象，Excel 直接可读 */
interface HealthExportRow {
  category: string
  metric: string
  object: string
  value: string | number
  note: string
}

const HEALTH_EXPORT_COLUMNS: ExportColumn<HealthExportRow>[] = [
  { key: 'category', label: '分类' },
  { key: 'metric', label: '指标' },
  { key: 'object', label: '对象' },
  { key: 'value', label: '数值' },
  { key: 'note', label: '说明' }
]

function buildHealthRows(report: PermissionHealth): HealthExportRow[] {
  const rows: HealthExportRow[] = []
  const add = (
    category: string,
    metric: string,
    object: string,
    value: string | number,
    note = ''
  ): void => {
    rows.push({ category, metric, object, value, note })
  }

  // 报告信息：与页面页脚同一口径
  add('报告信息', '生成人', reporterName.value, '')
  add('报告信息', '生成时间', generatedAt.value || '未提供', '')
  add('报告信息', '策略版本', '', auth.policyVersion)

  // 权限资产
  add('权限资产', '角色数', '', report.counts.role_count)
  add('权限资产', '权限点', '', report.counts.permission_count)
  add('权限资产', '当前角色授予', '', report.counts.assignment_count)
  add('权限资产', '数据范围规则', '', report.counts.scope_policy_count)

  // 决策
  add('决策', '统计窗口', '', report.decision_window_days, '天')
  add('决策', '允许', '', report.decisions.allow)
  add('决策', '被拒绝', '', report.decisions.deny)
  add('决策', '决策总数', '', report.decisions.total)
  add('决策', '拒绝比例', '', report.decisions.deny_rate, '%')

  // 风险清单
  for (const x of report.orphaned_policies) {
    add(
      '失效的权限规则',
      x.policy_name,
      `${x.role_code} / ${x.role_name}`,
      '',
      x.org_unit_id ? `组织 ${x.org_unit_id}` : '组织未提供'
    )
  }
  for (const x of report.all_scope_roles) {
    add('可见全公司的角色', x.policy_name, `${x.role_code} / ${x.role_name}`, '', '需重点复核')
  }
  for (const x of report.unused_roles) {
    add('闲置角色', '无授予', `${x.role_code} / ${x.role_name}`, '')
  }

  // 被拒绝 Top
  for (const x of report.decisions.top_denied_parties) {
    add('被拒绝最多的用户', '拒绝次数', x.party_id || '未提供', x.count)
  }
  for (const x of report.decisions.top_denied_actions) {
    add('被拒绝最多的动作', '拒绝次数', x.action || '未提供', x.count)
  }

  return rows
}

/** 导出当前权限体检数据为 UTF-8 with BOM 的 CSV（Excel 直接打开） */
function exportHealthCsv(): void {
  const report = health.value
  if (!report) {
    ElMessage.warning('体检报告尚未加载完成，暂不能导出')
    return
  }
  const rows = buildHealthRows(report)
  const filename = safeFileName(`权限体检报告_${generatedAt.value || '未标注时间'}`)
  downloadCsv(filename, rows, HEALTH_EXPORT_COLUMNS)
  ElMessage.success(`已导出 CSV（${rows.length} 行）`)
}

onMounted(load)
</script>

<template>
  <section class="page insights">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">组织与权限概览</h1>
        <TimeScopeNotice />
        <div class="page__desc">组织变更、待物化、权限风险，一屏看完；可打印为 PDF 作为季度体检报告</div>
      </div>
      <div class="page__actions">
        <el-button size="small" :disabled="!health" @click="exportHealthCsv">导出 CSV</el-button>
        <el-button size="small" @click="printReport">打印 / 导出 PDF</el-button>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        一屏看组织、变更和权限风险，也可以打印成季度体检报告。
      </template>
      <template #concept>
        组织看板看变更与待办；权限体检看角色、决策和被拒绝的情况。
      </template>
      <template #caution>
        这是治理建议，不会自动改任何权限；统计口径和生成时间在页脚，导出 CSV 只导出当前体检数据。
      </template>
    </PageIntro>

    <div class="page__body" v-loading="loading">
      <div v-if="error" class="card insights__error">{{ error }}</div>

      <template v-else>
        <div class="metric-grid">
          <div class="metric card">
            <div class="metric__label">组织节点</div>
            <div class="metric__value">{{ orgs.length }}</div>
          </div>
          <div class="metric card">
            <div class="metric__label">人员</div>
            <div class="metric__value">{{ peopleTotal }}</div>
          </div>
          <div class="metric card">
            <div class="metric__label">待处理变更</div>
            <div class="metric__value">{{ stats.pending }}</div>
          </div>
          <div class="metric card">
            <div class="metric__label">24h 待物化</div>
            <div class="metric__value" :class="{ 'is-risk': stale.length > 0 }">{{ stale.length }}</div>
          </div>
          <div class="metric card">
            <div class="metric__label">风险项</div>
            <div class="metric__value" :class="{ 'is-risk': riskCount > 0 }">{{ riskCount }}</div>
          </div>
        </div>

        <el-tabs v-model="activeTab" class="insights__tabs">
          <el-tab-pane label="组织看板" name="org">
            <div class="two-col">
              <div class="card">
                <div class="card__title">本月变更</div>
                <div class="stat-line"><span>本月变更（按生效日）</span><b>{{ stats.thisMonth }}</b></div>
                <div class="stat-line"><span>待确认</span><b>{{ stats.pending }}</b></div>
                <div class="stat-line"><span>已生效</span><b>{{ stats.effective }}</b></div>
                <div class="stat-line"><span>执行失败</span><b class="is-risk">{{ stats.failed }}</b></div>
                <div class="stat-line"><span>24h 未物化</span><b class="is-risk">{{ stale.length }}</b></div>
              </div>

              <div class="card">
                <div class="card__title">需要关注</div>
                <div v-if="!stale.length" class="empty">暂无 24h 未物化告警</div>
                <div v-for="s in stale.slice(0, 5)" :key="s.change_id" class="risk-row">
                  <div>
                    <code>{{ s.change_no }}</code>
                    <span class="risk-row__meta">{{ s.target_org_name || s.target_org_unit_id }}</span>
                  </div>
                  <span class="risk-row__badge">{{ s.hours_overdue }}h 超时</span>
                </div>
              </div>
            </div>

            <div class="card">
              <div class="card__title">最近变更</div>
              <table class="data-table">
                <thead><tr><th>工单号</th><th>类型</th><th>目标组织</th><th>生效日</th><th>状态</th><th>操作人</th></tr></thead>
                <tbody>
                  <tr v-for="c in recentChanges" :key="c.change_id">
                    <td><code>{{ c.change_no }}</code></td>
                    <td>{{ typeText(c.change_type) }}</td>
                    <td>{{ c.target_org_name || c.target_org_unit_id || '—' }}</td>
                    <td>{{ formatDate(c.effect_date) }}</td>
                    <td>{{ statusText(c.status) }}</td>
                    <td>{{ c.operator_name }}</td>
                  </tr>
                  <tr v-if="!recentChanges.length">
                    <td colspan="6">
                      <EmptyState
                        compact
                        title="还没有变更记录"
                        reason="最近变更列表为空，可能还没有发起过组织调整。"
                        next="去「组织变更」发起一次调整，生效后这里会显示。"
                      />
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </el-tab-pane>

          <el-tab-pane label="权限体检" name="health">
            <div v-if="health" class="two-col">
              <div class="card">
                <div class="card__title">权限资产</div>
                <div class="stat-line"><span>角色</span><b>{{ health.counts.role_count }}</b></div>
                <div class="stat-line"><span>权限点</span><b>{{ health.counts.permission_count }}</b></div>
                <div class="stat-line"><span>当前角色授予</span><b>{{ health.counts.assignment_count }}</b></div>
                <div class="stat-line"><span>数据范围规则</span><b>{{ health.counts.scope_policy_count }}</b></div>
              </div>
              <div class="card">
                <div class="card__title">最近 {{ health.decision_window_days }} 天决策</div>
                <div class="stat-line"><span>允许</span><b class="is-ok">{{ health.decisions.allow }}</b></div>
                <div class="stat-line"><span>被拒绝</span><b class="is-risk">{{ health.decisions.deny }}</b></div>
                <div class="stat-line"><span>被拒绝比例</span><b>{{ health.decisions.deny_rate }}%</b></div>
              </div>
            </div>

            <div v-if="health" class="card">
              <div class="card__title">风险清单</div>
              <div class="risk-summary">
                <span>失效的权限规则 {{ health.orphaned_policies.length }}</span>
                <span>可见全公司的角色 {{ health.all_scope_roles.length }}</span>
                <span>闲置角色 {{ health.unused_roles.length }}</span>
              </div>

              <h4>失效的权限规则</h4>
              <table class="data-table">
                <thead><tr><th>角色</th><th>规则</th><th>部门</th></tr></thead>
                <tbody>
                  <tr v-for="(x, i) in health.orphaned_policies" :key="i">
                    <td>{{ x.role_code }} / {{ x.role_name }}</td>
                    <td>{{ x.policy_name }}</td>
                    <td><code>{{ x.org_unit_id || '—' }}</code></td>
                  </tr>
                  <tr v-if="!health.orphaned_policies.length"><td colspan="3" class="empty">无失效的权限规则</td></tr>
                </tbody>
              </table>

              <h4>可见全公司的角色（需重点复核）</h4>
              <table class="data-table">
                <thead><tr><th>角色</th><th>规则</th></tr></thead>
                <tbody>
                  <tr v-for="(x, i) in health.all_scope_roles" :key="i">
                    <td>{{ x.role_code }} / {{ x.role_name }}</td>
                    <td>{{ x.policy_name }}</td>
                  </tr>
                  <tr v-if="!health.all_scope_roles.length"><td colspan="2" class="empty">没有可见全公司的角色</td></tr>
                </tbody>
              </table>

              <h4>闲置角色</h4>
              <table class="data-table">
                <thead><tr><th>角色</th></tr></thead>
                <tbody>
                  <tr v-for="(x, i) in health.unused_roles" :key="i">
                    <td>{{ x.role_code }} / {{ x.role_name }}</td>
                  </tr>
                  <tr v-if="!health.unused_roles.length"><td class="empty">所有角色都有授予</td></tr>
                </tbody>
              </table>
            </div>

            <div v-if="health" class="two-col">
              <div class="card">
                <div class="card__title">被拒绝最多的用户</div>
                <div v-for="(x, i) in health.decisions.top_denied_parties" :key="i" class="stat-line">
                  <span><code>{{ x.party_id }}</code></span><b>{{ x.count }}</b>
                </div>
                <div v-if="!health.decisions.top_denied_parties.length" class="empty">暂无 被拒绝</div>
              </div>
              <div class="card">
                <div class="card__title">被拒绝最多的动作</div>
                <div v-for="(x, i) in health.decisions.top_denied_actions" :key="i" class="stat-line">
                  <span><code>{{ x.action }}</code></span><b>{{ x.count }}</b>
                </div>
                <div v-if="!health.decisions.top_denied_actions.length" class="empty">暂无 被拒绝</div>
              </div>
            </div>
          </el-tab-pane>
        </el-tabs>

        <footer class="report-footer">
          <div class="report-footer__meta">
            <span>生成人：{{ reporterName }}</span>
            <span>生成时间：{{ generatedAt || '未提供' }}</span>
            <span>策略版本：{{ auth.policyVersion }}</span>
          </div>
          <div class="report-footer__disclaimer">本报告为治理建议，不自动修改任何权限</div>
        </footer>
      </template>
    </div>
  </section>
</template>

<style scoped lang="scss">
.insights .card {
  padding: 16px;
}

.metric-grid {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 10px;
  margin-bottom: 14px;
}

.metric {
  padding: 14px 16px;
}

.metric__label {
  font-size: 12px;
  color: #6b7280;
}

.metric__value {
  margin-top: 6px;
  font-size: 24px;
  font-weight: 700;
  color: #111827;
}

.metric__value.is-risk {
  color: #b91c1c;
}

.insights__tabs {
  margin-top: 4px;
}

.two-col {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
  margin-bottom: 12px;
}

.card__title {
  font-size: 14px;
  font-weight: 600;
  margin-bottom: 12px;
  color: #111827;
}

.insights .data-table {
  margin-top: 2px;
}

.stat-line {
  display: flex;
  justify-content: space-between;
  font-size: 13px;
  color: #4b5563;
  padding: 7px 0;
  border-bottom: 1px dashed #eef0f3;
}

.stat-line b {
  color: #111827;
}

.is-risk {
  color: #b91c1c !important;
}

.is-ok {
  color: #15803d !important;
}

.risk-row {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 0;
  border-bottom: 1px dashed #eef0f3;
  font-size: 12px;
}

.risk-row__meta {
  margin-left: 8px;
  color: #6b7280;
}

.risk-row__badge {
  color: #b45309;
  white-space: nowrap;
}

.risk-summary {
  display: flex;
  gap: 16px;
  font-size: 12px;
  color: #6b7280;
  margin-bottom: 10px;
}

h4 {
  font-size: 13px;
  color: #374151;
  margin: 16px 0 6px;
}

.empty {
  color: #9ca3af;
  font-size: 12px;
  padding: 12px 0;
}

.insights__error {
  color: #b91c1c;
  padding: 16px;
}

.report-footer {
  margin-top: 20px;
  padding: 14px 4px 4px;
  border-top: 1px solid #e5e7eb;
  font-size: 12px;
  color: #6b7280;
}

.report-footer__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 24px;
}

.report-footer__disclaimer {
  margin-top: 8px;
  font-size: 11px;
  color: #92400e;
}

@media print {
  :global(.app__header),
  :global(.app__banner) {
    display: none !important;
  }

  :global(.app__main) {
    padding: 0 !important;
  }

  .page__header .el-button {
    display: none;
  }

  .metric-grid {
    grid-template-columns: repeat(3, 1fr);
  }

  .two-col {
    grid-template-columns: 1fr;
  }

  .card {
    break-inside: avoid;
    box-shadow: none;
  }

  .report-footer {
    break-inside: avoid;
  }
}
</style>
