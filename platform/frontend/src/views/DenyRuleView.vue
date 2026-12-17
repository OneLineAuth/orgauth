<script setup lang="ts">
/** 禁止事项：DENY 优先于 ALLOW。给安全管理员/实施使用。 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { createDenyRule, deactivateDenyRule, getOrgTree, getResourceDetail, listDenyRules, listPersonsPage, listResources, updateDenyRule } from '@/api'
import type { DenyRule, DenyRulePayload, OrgTreeNode, PersonRow, ResourceActionItem, ResourceListItem } from '@/types'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import { PERMISSIONS } from '@/auth/permissions'

const auth = useAuthStore()
const orgStore = useOrgTreeStore()
const rows = ref<DenyRule[]>([])
/** 禁止事项接口只有 limit（无 page/size），前端本地分页；每页条数支持 10/20/50 */
const pageSize = ref(20)
const page = ref(1)
const pagedRows = computed(() => {
  const start = (page.value - 1) * pageSize.value
  return rows.value.slice(start, start + pageSize.value)
})

function onPageSizeChange(size: number): void {
  pageSize.value = size
  page.value = 1
}
const people = ref<PersonRow[]>([])
const peopleLoading = ref(false)
/** 已搜索过的人员（远程搜索会替换候选列表，已选人员要能一直显示姓名） */
const knownPeople = ref<Record<string, PersonRow>>({})

/** 人员远程搜索：5000 人下不能一次拉全量，只查一页候选项 */
async function searchPeople(keyword = ''): Promise<void> {
  peopleLoading.value = true
  try {
    const page = await listPersonsPage({ keyword, page: 1, size: 50 })
    people.value = page.items ?? []
    const known = { ...knownPeople.value }
    for (const p of people.value) known[p.party_id] = p
    knownPeople.value = known
  } catch {
    people.value = []
  } finally {
    peopleLoading.value = false
  }
}
const orgs = ref<OrgTreeNode[]>([])
const resources = ref<ResourceListItem[]>([])
const resourcesLoading = ref(false)
const resourceError = ref('')
const loading = ref(false)
const saving = ref(false)
const dialogVisible = ref(false)
const editing = ref<DenyRule | null>(null)

const canEdit = computed(() => auth.can(PERMISSIONS.ROLE_UPDATE))

/** 动作选项只来自「所选对象」的资源详情，禁止前端硬编码；value 是权限编码。 */
const actionOptions = ref<{ value: string; label: string; disabled: boolean }[]>([])
const actionsLoading = ref(false)
const actionError = ref('')
/** 权限编码 → 动作名，列表回显与预览共用；加载过的对象会逐步补全 */
const actionNames = ref<Record<string, string>>({})

/** 对象选项来自资源目录：只取已启用资源类型，禁止前端硬编码业务对象 */
const resourceOptions = computed(() =>
  resources.value
    .filter((r) => r.is_active)
    .map((r) => ({ value: r.resource_code, label: r.resource_name || r.resource_code }))
)

const form = reactive<DenyRulePayload>({
  party_id: '',
  action: '',
  resource_type: '',
  org_id: '',
  reason: '',
  is_active: true
})

const personOptions = computed(() =>
  people.value.map((p) => ({ value: p.party_id, label: `${p.name}（${p.party_code}）` }))
)
const orgOptions = computed(() =>
  [...orgs.value]
    .sort((a, b) => a.depth - b.depth)
    .map((o) => ({ value: o.org_unit_id, label: `${'　'.repeat(Math.max(0, o.depth - 1))}${o.org_name}` }))
)

function personName(id: string): string {
  return knownPeople.value[id]?.name ?? people.value.find((p) => p.party_id === id)?.name ?? id
}
function orgName(id: string | null | undefined): string {
  if (!id) return '全公司'
  return orgs.value.find((o) => o.org_unit_id === id)?.org_name ?? id
}
function actionLabel(action: string): string {
  return actionNames.value[action] ?? action
}
function resourceLabel(type: string | null | undefined): string {
  if (!type) return '全部对象'
  return resourceOptions.value.find((r) => r.value === type)?.label ?? type
}
/** 权限编码形如 order:delete，前缀即对象编码（历史规则缺 resource_type 时兜底） */
function resourceOfAction(action: string | null | undefined): string {
  if (!action || !action.includes(':')) return ''
  return action.slice(0, action.indexOf(':'))
}

function rememberActionNames(actions: ResourceActionItem[]): void {
  const next = { ...actionNames.value }
  for (const a of actions) {
    if (a.permission_code) next[a.permission_code] = a.action_name || a.permission_code
  }
  actionNames.value = next
}

/**
 * 选对象后拉该对象的动作。切换对象时调用方负责先清空已选动作，
 * 避免出现「对象 A + 动作 B」的无效组合。
 */
async function loadActions(resourceCode: string): Promise<void> {
  actionError.value = ''
  actionOptions.value = []
  if (!resourceCode) return
  actionsLoading.value = true
  try {
    const detail = await getResourceDetail(resourceCode)
    // 快速切换对象时丢弃过期响应
    if (form.resource_type !== resourceCode) return
    const actions = detail.actions ?? []
    rememberActionNames(actions)
    actionOptions.value = actions.map((a) => ({
      value: a.permission_code,
      label: a.action_name || a.permission_code,
      disabled: !a.enabled
    }))
  } catch (e) {
    if (form.resource_type !== resourceCode) return
    actionOptions.value = []
    actionError.value = (e as Error).message || '该对象的动作加载失败'
  } finally {
    if (form.resource_type === resourceCode) actionsLoading.value = false
  }
}

function onResourceChange(value: string): void {
  form.action = ''
  actionOptions.value = []
  actionError.value = ''
  if (value) void loadActions(value)
}

/** 列表里的动作名：按规则涉及的对象补拉一次，避免直接把权限编码展示给用户 */
async function loadLabelsForRows(rules: DenyRule[]): Promise<void> {
  const codes = [
    ...new Set(
      rules
        .map((r) => r.resource_type || resourceOfAction(r.action))
        .filter((c): c is string => Boolean(c))
    )
  ]
  await Promise.all(
    codes.map(async (code) => {
      try {
        const detail = await getResourceDetail(code)
        rememberActionNames(detail.actions ?? [])
      } catch {
        /* 单个对象加载失败不影响列表展示 */
      }
    })
  )
}

const preview = computed(() => {
  const who = personOptions.value.find((p) => p.value === form.party_id)?.label ?? form.party_id
  if (!who) return '先选择人员，再选择对象'
  if (!form.resource_type) return `${who}：请先选择对象`
  if (!form.action) return `${who}：请选择该对象下不能做的事`
  const action = actionLabel(form.action)
  const scope = form.org_id ? orgName(form.org_id) : '全公司'
  const object = resourceLabel(form.resource_type)
  return `${who} 不能${action}（${object}）；范围：${scope}`
})

async function load(): Promise<void> {
  loading.value = true
  resourcesLoading.value = true
  resourceError.value = ''
  try {
    await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    const [rules, tree] = await Promise.all([
      listDenyRules(200),
      viewCode
        ? getOrgTree({ view_code: viewCode, depth: 3 }).then((r) => r.nodes).catch(() => [])
        : Promise.resolve([])
    ])
    rows.value = rules
    orgs.value = tree
    // 人员候选只取第一页；输入关键词时走远程搜索，不再全量拉取
    void searchPeople('')
    if (page.value > 1 && (page.value - 1) * pageSize.value >= rows.value.length) page.value = 1
    void loadLabelsForRows(rules)
  } catch (e) {
    ElMessage.error((e as Error).message || '加载禁止事项失败')
  } finally {
    loading.value = false
  }

  // 资源目录失败不能拖垮整个页面：规则列表照常展示，只在对象选择处说明原因。
  try {
    const res = await listResources({ page: 1, size: 100 })
    resources.value = res.items ?? []
  } catch (e) {
    resources.value = []
    resourceError.value = (e as Error).message || '资源目录加载失败'
  } finally {
    resourcesLoading.value = false
  }
}

function openCreate(): void {
  editing.value = null
  form.party_id = ''
  form.action = ''
  form.resource_type = ''
  form.org_id = ''
  form.reason = ''
  form.is_active = true
  actionOptions.value = []
  actionError.value = ''
  dialogVisible.value = true
}

async function openEdit(row: DenyRule): Promise<void> {
  editing.value = row
  form.party_id = row.party_id
  form.action = row.action
  // 优先用规则里的对象；历史规则缺对象时按权限编码前缀反查
  form.resource_type = row.resource_type || resourceOfAction(row.action)
  form.org_id = row.org_id ?? ''
  form.reason = row.reason
  form.is_active = row.is_active
  actionOptions.value = []
  actionError.value = ''
  dialogVisible.value = true
  if (form.resource_type) {
    await loadActions(form.resource_type)
    // 规则里的动作可能已从动作清单移除：仍回显原值，避免保存时被静默改掉
    if (form.action && !actionOptions.value.some((a) => a.value === form.action)) {
      actionOptions.value = [
        ...actionOptions.value,
        { value: form.action, label: actionLabel(form.action), disabled: false }
      ]
    }
  }
}

async function submit(): Promise<void> {
  if (!form.party_id.trim()) {
    ElMessage.warning('请选择人员')
    return
  }
  if (!form.resource_type) {
    ElMessage.warning('请先选择对象')
    return
  }
  if (!form.action.trim()) {
    ElMessage.warning('请选择该对象下不能做的事')
    return
  }
  if (!form.reason.trim()) {
    ElMessage.warning('请填写原因')
    return
  }
  // 对象由动作推导：权限编码前缀即对象编码，两者必须一致，避免提交出无效组合。
  const actionResource = resourceOfAction(form.action)
  if (actionResource && actionResource !== form.resource_type) {
    ElMessage.warning('所选动作不属于当前对象，请重新选择')
    return
  }
  const payload: DenyRulePayload = {
    ...form,
    resource_type: actionResource || form.resource_type,
    action: form.action.trim()
  }
  saving.value = true
  try {
    if (editing.value) {
      await updateDenyRule(editing.value.deny_id, payload)
      ElMessage.success('禁止事项已更新')
    } else {
      await createDenyRule(payload)
      ElMessage.success('禁止事项已创建')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '保存失败')
  } finally {
    saving.value = false
  }
}

onMounted(load)

/**
 * 停用（软删除）：不物理删除规则。二次确认里写清"停用后判定立即不再命中"，
 * 避免管理员以为只是隐藏列表。
 */
async function deactivate(row: DenyRule): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认停用「${personName(row.party_id)} 不能${actionLabel(row.action)}」这条规则？\n停用后判定立即不再命中，规则仍保留在列表中（状态：停用）。`,
      '停用禁止事项',
      { type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await deactivateDenyRule(row.deny_id)
    ElMessage.success('禁止事项已停用，判定已立即不再命中')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message || '停用失败')
  }
}
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">禁止事项</h1>
        <TimeScopeNotice />
        <div class="page__desc">即使有权限，也不允许做的事；用于财务/法务等敏感操作</div>
      </div>
      <el-button v-if="canEdit" type="primary" size="small" @click="openCreate">新增禁止事项</el-button>
    </div>

    <PageIntro>
      <template #problem>
        给个别人加上“即使有权限也不许做”的黑名单，用于财务、法务等敏感操作。
      </template>
      <template #concept>
        判定时先看禁止事项，再看角色权限；命中禁止就直接拒绝。
      </template>
      <template #caution>
        规则只对指定人员生效；不选部门表示全公司；先选对象，再选该对象下的动作，原因必须填写。
      </template>
    </PageIntro>

    <div class="page__body">
      <div class="card deny-card">
        <el-alert
          class="page__alert"
          type="warning"
          :closable="false"
          show-icon
          title="禁止优先：先判断禁止事项，再看角色权限"
          description="不选部门表示全公司；先选对象，再选该对象下的动作。规则只对指定人员生效。"
        />

        <table class="data-table deny-table">
          <thead>
            <tr>
              <th>人员</th>
              <th>对象</th>
              <th>不能做什么</th>
              <th>范围</th>
              <th>原因</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="x in pagedRows" :key="x.deny_id">
              <td>{{ personName(x.party_id) }}</td>
              <td>{{ resourceLabel(x.resource_type) }}</td>
              <td>{{ actionLabel(x.action) }}</td>
              <td>{{ orgName(x.org_id) }}</td>
              <td>{{ x.reason }}</td>
              <td>
                <span class="badge" :class="x.is_active ? 'badge--red' : 'badge--gray'">
                  {{ x.is_active ? '生效' : '停用' }}
                </span>
              </td>
              <td>
                <el-button v-if="canEdit" size="small" text type="primary" @click="openEdit(x)">编辑</el-button>
                <el-button
                  v-if="canEdit && x.is_active"
                  size="small"
                  text
                  type="danger"
                  @click="deactivate(x)"
                >
                  停用
                </el-button>
                <span v-if="!canEdit" class="deny-readonly">只读</span>
              </td>
            </tr>
            <tr v-if="!loading && !rows.length">
              <td colspan="7">
                <EmptyState
                  compact
                  title="还没有禁止事项"
                  reason="可能还没有配置任何黑名单，或列表加载失败。"
                  next="点右上角「新增禁止事项」，先选人、再选对象和不能做的事，并填写原因。"
                />
              </td>
            </tr>
          </tbody>
        </table>

        <PagerBar
          v-model:page="page"
          :total="rows.length"
          :size="pageSize"
          @update:size="onPageSizeChange"
        />
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editing ? '编辑禁止事项' : '新增禁止事项'" width="600px">
      <el-form label-width="110px" label-position="left">
        <el-form-item label="人员" required>
          <el-select
            v-model="form.party_id"
            filterable
            remote
            :remote-method="searchPeople"
            :loading="peopleLoading"
            :disabled="!!editing"
            placeholder="搜索姓名或工号"
            style="width: 100%"
          >
            <el-option v-for="p in personOptions" :key="p.value" :label="p.label" :value="p.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="对象" required>
          <el-select
            v-model="form.resource_type"
            filterable
            :loading="resourcesLoading"
            :placeholder="resourceOptions.length ? '先选择对象，再选择动作' : '暂无可用对象'"
            style="width: 100%"
            @change="onResourceChange"
          >
            <el-option v-for="r in resourceOptions" :key="r.value" :label="r.label" :value="r.value" />
          </el-select>
          <div v-if="resourceError" class="deny-resource-hint deny-resource-hint--error">
            对象加载失败：{{ resourceError }}
          </div>
          <div v-else-if="!resourcesLoading && !resourceOptions.length" class="deny-resource-hint">
            还没有可用对象，请先到「资源目录」注册
          </div>
          <div v-else-if="resourceOptions.length" class="deny-resource-hint">
            先选对象，动作会按该对象自动列出。
          </div>
        </el-form-item>
        <el-form-item label="不能做什么" required>
          <el-select
            v-model="form.action"
            filterable
            :loading="actionsLoading"
            :disabled="!form.resource_type || !actionOptions.length"
            :placeholder="form.resource_type ? '选择该对象下的动作' : '请先选择对象'"
            style="width: 100%"
          >
            <el-option
              v-for="a in actionOptions"
              :key="a.value"
              :label="a.label"
              :value="a.value"
              :disabled="a.disabled"
            />
          </el-select>
          <div v-if="!form.resource_type" class="deny-resource-hint">请先选择对象</div>
          <div v-else-if="actionError" class="deny-resource-hint deny-resource-hint--error">
            动作加载失败：{{ actionError }}
          </div>
          <div v-else-if="!actionsLoading && form.resource_type && !actionOptions.length" class="deny-resource-hint">
            该对象下还没有动作
          </div>
        </el-form-item>
        <el-form-item label="范围">
          <el-select v-model="form.org_id" clearable filterable placeholder="不选=全公司" style="width: 100%">
            <el-option v-for="o in orgOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="原因" required>
          <el-input v-model="form.reason" placeholder="例如 财务数据禁止删除" />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.is_active" />
        </el-form-item>
      </el-form>

      <div class="deny-preview">
        <div class="deny-preview__label">规则预览</div>
        <div>{{ preview }}</div>
      </div>

      <template #footer>
        <el-button size="small" @click="dialogVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="saving" @click="submit">保存</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
.deny-card {
  padding: 16px;
}

.deny-table {
  margin-top: 12px;
}

.deny-empty {
  text-align: center;
  color: #9ca3af;
  padding: 20px 0;
}

.deny-readonly {
  color: #9ca3af;
  font-size: 12px;
}

.deny-preview {
  margin-top: 4px;
  padding: 10px 12px;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 6px;
  color: #92400e;
  font-size: 13px;
}

.deny-preview__label {
  font-size: 11px;
  color: #b45309;
  margin-bottom: 4px;
}

.deny-resource-hint {
  width: 100%;
  margin-top: 4px;
  font-size: 11px;
  line-height: 1.5;
  color: #9ca3af;
}

.deny-resource-hint--error {
  color: #b91c1c;
}
</style>
