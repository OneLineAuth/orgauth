<script setup lang="ts">
/**
 * 资源目录（V1.0 在线注册）
 *
 * 资源 = 受保护的对象类型；动作 = 挂在资源上的操作。权限码固定为
 * `resource_code:action_code`，因此编码在前后端都必须匹配 `^[a-z][a-z0-9_]*$`。
 *
 * 三个预设模板（合同 / 订单 / 客户）只是一次性填表，不落库、不可变；
 * 用户可改编码、名称与动作后再提交。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  appendResourceActions,
  createResource,
  disableResource,
  getResourceDetail,
  listResources
} from '@/api'
import type { ResourceAction, ResourceDetail, ResourceListItem } from '@/types'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import { useAuthStore } from '@/stores/auth'
import { useTimeMachineStore } from '@/stores/timeMachine'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'
import { PERMISSIONS, denyReason } from '@/auth/permissions'

/** 与后端 ResourceAdminAppService.CODE_PATTERN 保持同一条规则 */
const CODE_PATTERN = /^[a-z][a-z0-9_]*$/

interface ResourceTemplate {
  key: string
  label: string
  code: string
  name: string
  actions: ResourceAction[]
}

/** 预设模板：编码/名称/常见动作，点一下填进新建表单（可改） */
const templates: ResourceTemplate[] = [
  {
    key: 'contract',
    label: '合同',
    code: 'contract',
    name: '合同',
    actions: [
      { code: 'read', name: '查看合同' },
      { code: 'write', name: '编辑合同' },
      { code: 'delete', name: '删除合同' },
      { code: 'export', name: '导出合同' }
    ]
  },
  {
    key: 'order',
    label: '订单',
    code: 'order',
    name: '订单',
    actions: [
      { code: 'read', name: '查看订单' },
      { code: 'write', name: '编辑订单' },
      { code: 'delete', name: '删除订单' },
      { code: 'export', name: '导出订单' }
    ]
  },
  {
    key: 'customer',
    label: '客户',
    code: 'customer',
    name: '客户',
    actions: [
      { code: 'read', name: '查看客户' },
      { code: 'write', name: '编辑客户' },
      { code: 'delete', name: '删除客户' },
      { code: 'export', name: '导出客户' }
    ]
  }
]

const auth = useAuthStore()
const tm = useTimeMachineStore()

// ---------------------------------------------------------------- 列表
const rows = ref<ResourceListItem[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const keyword = ref('')
const loading = ref(false)
const loadError = ref('')

const writeDeniedReason = computed(() =>
  denyReason(tm.readOnly, auth.can(PERMISSIONS.RESOURCE_REGISTER), PERMISSIONS.RESOURCE_REGISTER)
)

async function load(): Promise<void> {
  loading.value = true
  loadError.value = ''
  try {
    const res = await listResources({
      page: page.value,
      size: size.value,
      keyword: keyword.value
    })
    rows.value = res.items ?? []
    total.value = Number(res.total) || 0
  } catch (e) {
    rows.value = []
    total.value = 0
    loadError.value = errorText(e, '资源列表加载失败')
  } finally {
    loading.value = false
  }
}

function onSearch(): void {
  page.value = 1
  void load()
}

function onPageChange(current: number): void {
  page.value = current
  void load()
}

function onPageSizeChange(pageSize: number): void {
  size.value = pageSize
  page.value = 1
  void load()
}

// ---------------------------------------------------------------- 新建资源
const createVisible = ref(false)
const creating = ref(false)
const createAttempted = ref(false)
const createActions = ref<ResourceAction[]>([])
const createForm = reactive({ resource_code: '', resource_name: '' })

const codeError = computed(() => {
  const code = createForm.resource_code.trim()
  if (!code) return '资源编码必填'
  if (!CODE_PATTERN.test(code)) return '需小写字母开头，仅含小写字母、数字、下划线'
  if (code.length > 64) return '资源编码不超过 64 个字符'
  return ''
})

const nameError = computed(() => (createForm.resource_name.trim() ? '' : '资源名称必填'))

const actionError = computed(() => actionsError(createActions.value))

function actionsError(list: ResourceAction[]): string {
  if (!list.length) return '至少需要一个动作'
  const seen = new Set<string>()
  for (const action of list) {
    const code = action.code.trim()
    if (!code) return '动作编码不能为空'
    if (!CODE_PATTERN.test(code)) return `动作编码「${code}」需匹配 ^[a-z][a-z0-9_]*$`
    if (code.length > 60) return '动作编码不超过 60 个字符'
    if (seen.has(code)) return `动作编码重复：${code}`
    seen.add(code)
    if (!action.name.trim()) return '动作中文名不能为空'
  }
  return ''
}

function openCreate(): void {
  createForm.resource_code = ''
  createForm.resource_name = ''
  createActions.value = [{ code: '', name: '' }]
  createAttempted.value = false
  createVisible.value = true
}

function applyTemplate(template: ResourceTemplate): void {
  createForm.resource_code = template.code
  createForm.resource_name = template.name
  createActions.value = template.actions.map((a) => ({ ...a }))
  createAttempted.value = false
}

function addAction(list: ResourceAction[]): void {
  list.push({ code: '', name: '' })
}

function removeAction(list: ResourceAction[], index: number): void {
  if (list.length <= 1) return
  list.splice(index, 1)
}

async function submitCreate(): Promise<void> {
  createAttempted.value = true
  const firstError = codeError.value || nameError.value || actionError.value
  if (firstError) {
    ElMessage.warning(firstError)
    return
  }
  creating.value = true
  try {
    await createResource({
      resource_code: createForm.resource_code.trim(),
      resource_name: createForm.resource_name.trim(),
      actions: createActions.value.map((a) => ({ code: a.code.trim(), name: a.name.trim() }))
    })
    ElMessage.success('资源已创建，对应权限已生成')
    createVisible.value = false
    page.value = 1
    await load()
  } catch (e) {
    ElMessage.error(errorText(e, '创建资源失败'))
  } finally {
    creating.value = false
  }
}

// ---------------------------------------------------------------- 查看详情（只读）
const detailVisible = ref(false)
const detailLoading = ref(false)
const detailError = ref('')
const detailTarget = ref<ResourceListItem | null>(null)
const detail = ref<ResourceDetail | null>(null)

async function openDetail(row: ResourceListItem): Promise<void> {
  detailTarget.value = row
  detail.value = null
  detailError.value = ''
  detailVisible.value = true
  detailLoading.value = true
  try {
    detail.value = await getResourceDetail(row.resource_code)
  } catch (e) {
    detailError.value = errorText(e, '资源详情加载失败')
  } finally {
    detailLoading.value = false
  }
}

// ---------------------------------------------------------------- 追加动作
const appendVisible = ref(false)
const appending = ref(false)
const appendAttempted = ref(false)
const appendTarget = ref<ResourceListItem | null>(null)
const appendActions = ref<ResourceAction[]>([])

const appendActionError = computed(() => actionsError(appendActions.value))

function openAppend(row: ResourceListItem): void {
  appendTarget.value = row
  appendActions.value = [{ code: '', name: '' }]
  appendAttempted.value = false
  appendVisible.value = true
}

async function submitAppend(): Promise<void> {
  appendAttempted.value = true
  const target = appendTarget.value
  if (!target) return
  if (appendActionError.value) {
    ElMessage.warning(appendActionError.value)
    return
  }
  appending.value = true
  try {
    const res = await appendResourceActions(target.resource_code, {
      actions: appendActions.value.map((a) => ({ code: a.code.trim(), name: a.name.trim() }))
    })
    ElMessage.success(`已追加 ${res.appended_actions?.length ?? appendActions.value.length} 个动作`)
    appendVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error(errorText(e, '追加动作失败'))
  } finally {
    appending.value = false
  }
}

// ---------------------------------------------------------------- 停用（软删）
async function onDisable(row: ResourceListItem): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确定停用资源「${row.resource_name}（${row.resource_code}）」吗？停用后不能再新增授权，编码也不会释放。`,
      '停用资源',
      { type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    const res = await disableResource(row.resource_code)
    ElMessage.success(res.already_disabled ? '资源已处于停用状态' : '资源已停用')
    await load()
  } catch (e) {
    const count = rolePermissionCount(e)
    if ((e as { httpStatus?: number }).httpStatus === 409 && count !== null) {
      ElMessage.error(`该资源仍被 ${count} 条角色授权引用，请先解除`)
    } else {
      ElMessage.error(errorText(e, '停用失败'))
    }
  }
}

/** 409 TS-RES-1002 的 data.role_permission_count（http 层已把它挂到 error.data） */
function rolePermissionCount(e: unknown): number | null {
  const data = (e as { data?: { role_permission_count?: unknown } }).data
  const raw = data?.role_permission_count
  if (raw === undefined || raw === null) return null
  const count = typeof raw === 'number' ? raw : Number(raw)
  return Number.isFinite(count) ? count : null
}

function errorText(e: unknown, fallback: string): string {
  const message = (e as { message?: string }).message
  return message || fallback
}

onMounted(() => {
  void load()
})
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">资源目录</h1>
        <TimeScopeNotice />
        <div class="page__desc">
          注册受保护的资源类型及动作；权限码由「资源编码:动作编码」生成
          <span v-if="tm.readOnly" class="readonly-tag">只读</span>
        </div>
      </div>
      <div class="page__actions">
        <el-tooltip :content="writeDeniedReason" placement="bottom" :disabled="!writeDeniedReason">
          <span>
            <el-button type="primary" size="small" :disabled="!!writeDeniedReason" @click="openCreate">
              + 新建资源
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        把业务系统里需要被授权的对象和动作登记进来，角色才能勾选这些权限。
      </template>
      <template #concept>
        一个资源是一类受保护对象（如合同），动作是它上面的操作；权限码由“资源编码:动作编码”组成。
      </template>
      <template #caution>
        停用资源不会释放编码，也不影响历史审计；如果仍被角色授权引用，需要先解除引用才能停用。
      </template>
    </PageIntro>

    <div class="page__body">
      <div class="card resource-card">
        <div class="table-toolbar">
          <el-input
            v-model="keyword"
            size="small"
            placeholder="搜索资源名称/编码"
            clearable
            style="width: 260px"
            @keyup.enter="onSearch"
            @clear="onSearch"
          />
          <el-button size="small" @click="onSearch">搜索</el-button>
          <span class="table-toolbar__hint">
            已停用的资源仍保留编码、不可复用；停用不影响历史审计与已发生的授权记录
          </span>
        </div>

        <el-alert
          v-if="loadError"
          class="page__alert"
          type="error"
          :closable="false"
          show-icon
          :title="loadError"
        >
          <el-button size="small" text type="primary" @click="load">重试</el-button>
        </el-alert>

        <div v-loading="loading" class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th style="width: 180px">资源编码</th>
                <th>资源名称</th>
                <th style="width: 100px">动作数</th>
                <th style="width: 100px">权限数</th>
                <th style="width: 100px">状态</th>
                <th style="width: 160px">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in rows" :key="row.resource_code">
                <td><code>{{ row.resource_code }}</code></td>
                <td><strong>{{ row.resource_name }}</strong></td>
                <td>{{ row.action_count }}</td>
                <td>{{ row.permission_count }}</td>
                <td>
                  <span class="badge" :class="row.is_active ? 'badge--green' : 'badge--gray'">
                    {{ row.is_active ? '启用' : '已停用' }}
                  </span>
                </td>
                <td>
                  <el-button text type="primary" size="small" @click="openDetail(row)">
                    查看
                  </el-button>
                  <el-button
                    text
                    type="primary"
                    size="small"
                    :disabled="!!writeDeniedReason || !row.is_active"
                    @click="openAppend(row)"
                  >
                    追加动作
                  </el-button>
                  <el-button
                    text
                    type="danger"
                    size="small"
                    :disabled="!!writeDeniedReason || !row.is_active"
                    @click="onDisable(row)"
                  >
                    停用
                  </el-button>
                </td>
              </tr>
              <tr v-if="!loading && !rows.length">
                <td colspan="6">
                  <EmptyState
                    v-if="!loadError"
                    compact
                    title="还没有资源"
                    reason="还没有登记任何资源，或搜索关键词没有命中。"
                    next="点右上角「+ 新建资源」，可从合同/订单/客户模板开始，至少配置一个动作。"
                  />
                  <div v-else class="table-empty">资源加载失败，请重试</div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <PagerBar
          :page="page"
          :total="total"
          :size="size"
          @update:page="onPageChange"
          @update:size="onPageSizeChange"
        />
      </div>
    </div>

    <!-- 查看详情：只读动作清单，不提供编辑 -->
    <el-drawer v-model="detailVisible" title="资源详情" size="620px" destroy-on-close>
      <div v-if="detailLoading" class="detail-loading">正在加载资源详情…</div>

      <div v-else-if="detailError" class="state-block state-block--error">
        <div class="state-block__title">资源详情加载失败</div>
        <div class="state-block__desc">{{ detailError }}</div>
        <el-button v-if="detailTarget" size="small" @click="openDetail(detailTarget)">重试</el-button>
      </div>

      <template v-else-if="detail">
        <dl class="kv">
          <dt>资源编码</dt>
          <dd><code>{{ detail.resource_code }}</code></dd>
          <dt>资源名称</dt>
          <dd>{{ detail.resource_name }}</dd>
          <dt>状态</dt>
          <dd>
            <span class="badge" :class="detail.is_active ? 'badge--green' : 'badge--gray'">
              {{ detail.is_active ? '启用' : '已停用' }}
            </span>
          </dd>
        </dl>

        <div class="detail-section-title">动作清单（{{ detail.actions.length }}）</div>
        <div class="detail-hint">
          权限码由「资源编码:动作编码」生成；本页只读，不提供编辑。
        </div>
        <table v-if="detail.actions.length" class="data-table action-detail-table">
          <thead>
            <tr>
              <th>动作编码</th>
              <th>动作名称</th>
              <th>对应权限编码</th>
              <th style="width: 90px">状态</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="action in detail.actions" :key="action.action_code">
              <td><code>{{ action.action_code }}</code></td>
              <td>{{ action.action_name || '—' }}</td>
              <td><code>{{ action.permission_code }}</code></td>
              <td>
                <span class="badge" :class="action.enabled ? 'badge--green' : 'badge--gray'">
                  {{ action.enabled ? '启用' : '停用' }}
                </span>
              </td>
            </tr>
          </tbody>
        </table>
        <div v-else class="detail-empty">该资源还没有任何动作。</div>
      </template>
    </el-drawer>

    <!-- 新建资源 -->
    <el-dialog v-model="createVisible" title="新建资源" width="700px" :close-on-click-modal="false">
      <div class="template-bar">
        <span class="template-bar__label">预设模板</span>
        <el-button
          v-for="t in templates"
          :key="t.key"
          size="small"
          plain
          @click="applyTemplate(t)"
        >
          {{ t.label }}
        </el-button>
        <span class="template-bar__hint">一键填入编码、名称与 read/write/delete/export，可修改后提交</span>
      </div>

      <el-form label-width="96px" label-position="left">
        <el-form-item label="资源编码" required :error="createAttempted ? codeError : ''">
          <el-input
            v-model="createForm.resource_code"
            placeholder="如 contract"
            maxlength="64"
            show-word-limit
          />
          <div class="field-hint">^[a-z][a-z0-9_]*$：小写字母开头，仅含小写字母、数字、下划线</div>
        </el-form-item>

        <el-form-item label="资源名称" required :error="createAttempted ? nameError : ''">
          <el-input v-model="createForm.resource_name" placeholder="如 合同" maxlength="64" />
        </el-form-item>

        <el-form-item label="动作清单" required :error="createAttempted ? actionError : ''">
          <div class="action-editor">
            <div v-for="(action, index) in createActions" :key="index" class="action-row">
              <el-input
                v-model="action.code"
                size="small"
                placeholder="动作编码，如 read"
                style="width: 190px"
              />
              <el-input
                v-model="action.name"
                size="small"
                placeholder="中文名，如 查看合同"
                style="width: 240px"
              />
              <el-button
                text
                type="danger"
                size="small"
                :disabled="createActions.length <= 1"
                @click="removeAction(createActions, index)"
              >
                删除
              </el-button>
            </div>
            <el-button text type="primary" size="small" @click="addAction(createActions)">
              + 添加动作
            </el-button>
            <div class="field-hint">
              权限码 = 资源编码:动作编码（如 contract:read）；动作编码规则与资源编码相同，≤60 字符
            </div>
          </div>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button size="small" @click="createVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="creating" @click="submitCreate">
          创建
        </el-button>
      </template>
    </el-dialog>

    <!-- 追加动作 -->
    <el-dialog
      v-model="appendVisible"
      :title="`追加动作 · ${appendTarget?.resource_name ?? ''}`"
      width="660px"
      :close-on-click-modal="false"
    >
      <div class="append-target">
        资源编码：<code>{{ appendTarget?.resource_code }}</code>
      </div>

      <el-form label-width="96px" label-position="left">
        <el-form-item label="动作清单" required :error="appendAttempted ? appendActionError : ''">
          <div class="action-editor">
            <div v-for="(action, index) in appendActions" :key="index" class="action-row">
              <el-input
                v-model="action.code"
                size="small"
                placeholder="动作编码，如 read"
                style="width: 190px"
              />
              <el-input
                v-model="action.name"
                size="small"
                placeholder="中文名，如 查看合同"
                style="width: 240px"
              />
              <el-button
                text
                type="danger"
                size="small"
                :disabled="appendActions.length <= 1"
                @click="removeAction(appendActions, index)"
              >
                删除
              </el-button>
            </div>
            <el-button text type="primary" size="small" @click="addAction(appendActions)">
              + 添加动作
            </el-button>
            <div class="field-hint">动作编码不能与该资源已有动作重复；追加后会同步生成权限行</div>
          </div>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button size="small" @click="appendVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="appending" @click="submitAppend">
          追加
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
.resource-card {
  padding: 16px;
}

.table-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.table-toolbar__hint {
  font-size: 11px;
  color: #9ca3af;
}

.table-wrap {
  min-height: 120px;
}

.table-empty {
  padding: 28px 0;
  text-align: center;
  color: #9ca3af;
}

.page__alert {
  margin-bottom: 12px;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

.template-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 16px;
  padding: 10px 12px;
  background: #f8fafc;
  border: 1px solid #eef0f3;
  border-radius: 6px;
}

.template-bar__label {
  font-size: 12px;
  color: #6b7280;
}

.template-bar__hint {
  font-size: 11px;
  color: #9ca3af;
}

.field-hint {
  width: 100%;
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.5;
  color: #9ca3af;
}

.action-editor {
  width: 100%;
}

.action-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.append-target {
  margin-bottom: 12px;
  font-size: 13px;
  color: #4b5563;
}

.detail-loading {
  font-size: 13px;
  color: #6b7280;
}

.kv {
  display: grid;
  grid-template-columns: 92px 1fr;
  gap: 8px 12px;
  font-size: 13px;
  margin: 0 0 16px;

  dt {
    color: #6b7280;
  }

  dd {
    margin: 0;
    color: #111827;
    word-break: break-word;
  }
}

.detail-section-title {
  margin: 8px 0 4px;
  padding-top: 12px;
  border-top: 1px solid #eef0f3;
  font-size: 13px;
  font-weight: 600;
  color: #111827;
}

.detail-hint {
  margin-bottom: 8px;
  font-size: 11px;
  color: #9ca3af;
}

.action-detail-table code {
  font-size: 12px;
}

.detail-empty {
  padding: 20px 0;
  text-align: center;
  color: #9ca3af;
  font-size: 12px;
}
</style>
