<script setup lang="ts">
/**
 * 集合管理（ADR-016，最小闭环）
 *
 * - 集合只有「编码 + 名称」：不设类型/分类，也不设父集合（D1）。
 * - 成员只在展开接口出现；判定侧只认 `collection_id@version`（D6）。
 * - `filtered_out_count` 是"可解释性"字段：缺失就显示"—"，绝不补 0（R1）。
 *
 * 本页只读管理元数据 + 展开成员，不实现成员/规则 CRUD（不在本次闭环范围）。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  changeCollectionMembers,
  createCollection,
  expandCollectionMembers,
  getCollection,
  getOrgTree,
  listCollections
} from '@/api'
import type {
  CollectionDetail,
  CollectionMemberChangeResult,
  CollectionMemberExpansion,
  CollectionSummary,
  OrgTreeNode
} from '@/types'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import TermTooltip from '@/components/Guidance/TermTooltip.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import OrgTree from '@/components/OrgTree/index.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'
import { PERMISSIONS } from '@/auth/permissions'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { formatDateTime } from '@/utils/datetime'

const CODE_MAX = 64
const NAME_MAX = 200

const auth = useAuthStore()
const tm = useTimeMachineStore()
const orgStore = useOrgTreeStore()

const rows = ref<CollectionSummary[]>([])
const loading = ref(false)
const loadError = ref('')

/** 集合列表接口返回全量（无 page/size），前端本地分页；每页条数支持 10/20/50 */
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

const canCreate = computed(() => !tm.readOnly && auth.can(PERMISSIONS.ROLE_UPDATE))
const createDeniedReason = computed(() => {
  if (tm.readOnly) return '历史时点只读，请先回到今天（不能新建集合）'
  if (!auth.can(PERMISSIONS.ROLE_UPDATE)) return `缺少权限 ${PERMISSIONS.ROLE_UPDATE}`
  return ''
})

/** 后端 message 是权威文案（400/409 都靠它区分"参数错"与"编码冲突"） */
function errorText(e: unknown, fallback: string): string {
  const message = (e as { message?: string }).message
  return message && message.trim() ? message : fallback
}

async function load(): Promise<void> {
  loading.value = true
  loadError.value = ''
  try {
    rows.value = await listCollections()
    if (page.value > 1 && (page.value - 1) * pageSize.value >= rows.value.length) page.value = 1
  } catch (e) {
    rows.value = []
    loadError.value = errorText(e, '集合列表加载失败')
  } finally {
    loading.value = false
  }
}

// ---------------------------------------------------------------- 新建集合
const createVisible = ref(false)
const creating = ref(false)
const createAttempted = ref(false)
const createError = ref('')
const createForm = reactive<{ collection_code: string; collection_name: string }>({
  collection_code: '',
  collection_name: ''
})

const createCodeError = computed(() => {
  const code = createForm.collection_code.trim()
  if (!code) return '集合编码必填'
  if (code.length > CODE_MAX) return `集合编码不超过 ${CODE_MAX} 个字符`
  return ''
})
const createNameError = computed(() => {
  const name = createForm.collection_name.trim()
  if (!name) return '集合名称必填'
  if (name.length > NAME_MAX) return `集合名称不超过 ${NAME_MAX} 个字符`
  return ''
})

function openCreate(): void {
  if (!canCreate.value) return
  createForm.collection_code = ''
  createForm.collection_name = ''
  createAttempted.value = false
  createError.value = ''
  createVisible.value = true
}

async function submitCreate(): Promise<void> {
  createAttempted.value = true
  createError.value = ''
  const firstError = createCodeError.value || createNameError.value
  if (firstError) {
    createError.value = firstError
    return
  }
  creating.value = true
  try {
    const res = await createCollection({
      collection_code: createForm.collection_code.trim(),
      collection_name: createForm.collection_name.trim()
    })
    createVisible.value = false
    ElMessage.success(`集合 ${res.collection_code || createForm.collection_code.trim()} 已创建`)
    await load()
  } catch (e) {
    // 400（参数/编码格式）与 409（编码重复）都直接展示后端 message
    createError.value = errorText(e, '新建集合失败')
  } finally {
    creating.value = false
  }
}

// ---------------------------------------------------------------- 详情抽屉
const detailVisible = ref(false)
const detailLoading = ref(false)
const detailError = ref('')
const active = ref<CollectionSummary | null>(null)
const detail = ref<CollectionDetail | null>(null)

const membersLoading = ref(false)
const membersError = ref('')
const memberExpansion = ref<CollectionMemberExpansion | null>(null)

const currentVersion = computed(
  () => detail.value?.current_version ?? active.value?.current_version ?? 0
)
const memberCount = computed(() => detail.value?.member_count ?? active.value?.member_count ?? 0)
const isActive = computed(() => detail.value?.active ?? active.value?.active ?? active.value?.is_active ?? false)
/** 详情字段优先取接口响应，接口未返回时才回落到列表行（避免抽屉显示旧值） */
const detailCode = computed(() => detail.value?.collection_code ?? active.value?.collection_code ?? '—')
const detailName = computed(() => detail.value?.collection_name ?? active.value?.collection_name ?? '—')
const detailId = computed(() => detail.value?.collection_id ?? active.value?.collection_id ?? '—')
const detailCreatedAt = computed(() => detail.value?.created_at ?? null)

/** 过滤计数：详情优先，展开后再用展开结果覆盖；都没有就是"未知"，不是 0 */
const filteredOutCount = computed<number | null>(() => {
  const fromMembers = memberExpansion.value?.filtered_out_count
  if (typeof fromMembers === 'number') return fromMembers
  const fromDetail = detail.value?.filtered_out_count
  return typeof fromDetail === 'number' ? fromDetail : null
})
const filteredOutText = computed(() =>
  filteredOutCount.value === null ? '—（展开成员后可见）' : String(filteredOutCount.value)
)

const memberStats = computed(() => {
  const m = memberExpansion.value
  if (!m) return ''
  const reported = typeof m.member_count === 'number' ? m.member_count : '—'
  const visible = typeof m.visible_count === 'number' ? m.visible_count : '—'
  const filtered = typeof m.filtered_out_count === 'number' ? m.filtered_out_count : '—'
  return `可见 ${visible} / 上报 ${reported} / 被隔离过滤 ${filtered}`
})

/**
 * 成员 id → 组织名称。
 *
 * 优先用后端展开接口返回的 `members[].org_unit_name`（authz 通过 org 内部接口补的）；
 * 后端没给名称时，用既有组织树接口（getOrgTree）兜底；都拿不到就回落显示编码。
 * 绝不因为"名字取不到"让成员列表失败。
 */
const orgNameById = ref<Record<string, string>>({})
const orgNamesLoading = ref(false)

async function ensureOrgNames(): Promise<void> {
  if (Object.keys(orgNameById.value).length || orgNamesLoading.value) return
  orgNamesLoading.value = true
  try {
    const hasView = await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    if (!hasView || !viewCode) return
    const tree = await getOrgTree({ view_code: viewCode })
    const map: Record<string, string> = {}
    for (const node of tree.nodes ?? []) map[node.org_unit_id] = node.org_name
    orgNameById.value = map
  } catch {
    /* 名称只是展示信息，取不到就显示编码 */
  } finally {
    orgNamesLoading.value = false
  }
}

const memberRows = computed(() => {
  const ids = memberExpansion.value?.org_unit_ids ?? []
  const fromBackend: Record<string, string> = {}
  for (const m of memberExpansion.value?.members ?? []) {
    if (m.org_unit_id && m.org_unit_name) fromBackend[m.org_unit_id] = m.org_unit_name
  }
  return ids.map((id) => ({
    org_unit_id: id,
    org_name: fromBackend[id] || orgNameById.value[id] || ''
  }))
})

/** 详情失败要展示具体原因（网络 / HTTP 状态 / 后端错误码），不能只写“加载失败” */
function detailErrorText(e: unknown): string {
  const err = e as { message?: string; code?: string; httpStatus?: number }
  const parts: string[] = []
  parts.push(err.message?.trim() || '集合详情加载失败')
  if (typeof err.httpStatus === 'number') parts.push(`HTTP ${err.httpStatus}`)
  if (err.code && err.code !== 'ERR_BAD_REQUEST' && err.code !== 'NETWORK') {
    parts.push(`错误码 ${err.code}`)
  }
  return parts.join('；')
}

async function openDetail(row: CollectionSummary): Promise<void> {
  active.value = row
  detail.value = null
  detailError.value = ''
  memberExpansion.value = null
  membersError.value = ''
  lastChange.value = null
  detailVisible.value = true
  detailLoading.value = true
  try {
    detail.value = await getCollection(row.collection_id)
  } catch (e) {
    detailError.value = detailErrorText(e)
  } finally {
    detailLoading.value = false
  }
}

async function expandMembers(): Promise<void> {
  if (!active.value) return
  if (currentVersion.value <= 0) {
    ElMessage.warning('当前版本为 0（尚未物化），展开结果为空；判定会按 DENY 处理')
    return
  }
  membersLoading.value = true
  membersError.value = ''
  try {
    memberExpansion.value = await expandCollectionMembers(
      active.value.collection_id,
      currentVersion.value,
      auth.me?.party_id
    )
    if (!memberExpansion.value.members?.some((m) => m.org_unit_name)) {
      void ensureOrgNames()
    }
  } catch (e) {
    memberExpansion.value = null
    membersError.value = errorText(e, '成员展开失败')
  } finally {
    membersLoading.value = false
  }
}

// ---------------------------------------------------------------- 成员增删
/**
 * 成员变更（POST /collections/{id}/members）：
 *  - add/remove 都是 org_unit_id 数组；两者不能同时为空（400 TS-COM-9001）；
 *  - 后端在同一事务里闭合旧行 + 插新行并物化新版本；
 *  - 本页只做“提交后刷新”，不自行推算版本号或成员数。
 */
const memberSaving = ref(false)
const lastChange = ref<CollectionMemberChangeResult | null>(null)

const addVisible = ref(false)
const addSaving = ref(false)
const addError = ref('')
const addErrorCode = ref('')
const addSelected = ref<OrgTreeNode[]>([])
const addCheckedIds = computed(() => addSelected.value.map((n) => n.org_unit_id))

function openAddMembers(): void {
  if (!canCreate.value || !active.value) return
  addSelected.value = []
  addError.value = ''
  addErrorCode.value = ''
  addVisible.value = true
}

/** OrgTree 多选回调：同一节点再次点击即取消 */
function onOrgCheck(node: OrgTreeNode, checked: boolean): void {
  if (checked) {
    if (!addSelected.value.some((n) => n.org_unit_id === node.org_unit_id)) {
      addSelected.value = [...addSelected.value, node]
    }
  } else {
    addSelected.value = addSelected.value.filter((n) => n.org_unit_id !== node.org_unit_id)
  }
}

function removeSelected(node: OrgTreeNode): void {
  addSelected.value = addSelected.value.filter((n) => n.org_unit_id !== node.org_unit_id)
}

/** 统一展示后端 message（400 TS-COM-9001 的结构错误必须原样展示） */
function memberError(e: unknown, fallback: string): void {
  addError.value = errorText(e, fallback)
  const code = (e as { code?: string }).code
  addErrorCode.value = code && code !== 'ERR_BAD_REQUEST' ? code : ''
}

/** 变更成功后的统一刷新与提示：以响应里的新版本/成员数为准 */
async function applyMemberChange(res: CollectionMemberChangeResult, action: string): Promise<void> {
  lastChange.value = res
  if (detail.value) {
    detail.value = {
      ...detail.value,
      member_count: res.member_count,
      current_version: res.collection_version
    }
  }
  if (active.value) {
    active.value = {
      ...active.value,
      member_count: res.member_count,
      current_version: res.collection_version
    }
  }

  ElMessage.success(
    `${action}：新增 ${res.added} 个、移除 ${res.removed} 个。成员变更会生成新版本 v${res.collection_version}（当前成员 ${res.member_count} 个）。请到「AI 沙箱试算」用集合范围试一次判定。`
  )

  // 以后端详情为准再刷一次，避免本地合并与物化结果不一致
  if (active.value) {
    try {
      detail.value = await getCollection(active.value.collection_id)
    } catch {
      /* 列表/详情已有新版本，刷新失败不覆盖成功提示 */
    }
  }
  // 已展开过才重新展开：新版本才能看到最新成员
  if (memberExpansion.value) await expandMembers()
  await load()
}

async function submitAddMembers(): Promise<void> {
  if (!active.value || !canCreate.value) return
  addError.value = ''
  addErrorCode.value = ''
  if (addSelected.value.length === 0) {
    addError.value = '请至少选择一个组织节点；add 与 remove 不能同时为空'
    return
  }
  addSaving.value = true
  try {
    const res = await changeCollectionMembers(active.value.collection_id, {
      add: addSelected.value.map((n) => n.org_unit_id),
      remove: []
    })
    addVisible.value = false
    await applyMemberChange(res, '已添加成员')
  } catch (e) {
    // 400 TS-COM-9001：结构非法（如 add/remove 同时空）——展示后端 message
    memberError(e, '添加成员失败')
  } finally {
    addSaving.value = false
  }
}

async function removeMember(orgUnitId: string): Promise<void> {
  if (!active.value || !canCreate.value) return
  try {
    await ElMessageBox.confirm(
      `确认从集合移除 ${orgUnitId}？成员变更会生成新版本；已引用旧版本的判定不会自动改写，请用「AI 沙箱试算」复验。`,
      '移除成员',
      {
        type: 'warning',
        confirmButtonText: '移除',
        cancelButtonText: '取消'
      }
    )
  } catch {
    return
  }
  memberSaving.value = true
  try {
    const res = await changeCollectionMembers(active.value.collection_id, {
      add: [],
      remove: [orgUnitId]
    })
    await applyMemberChange(res, `已移除 ${orgUnitId}`)
  } catch (e) {
    ElMessage.error(errorText(e, '移除成员失败'))
  } finally {
    memberSaving.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">
          集合管理
          <TermTooltip
            term="集合"
            definition="跨组织的“临时圈子”，只作为授权的范围来源，不改变行政隶属。"
            example="把 3 家电厂组成“火电板块”集合，按板块授权，但各厂仍归各自法人。"
          />
        </h1>
        <TimeScopeNotice />
        <div class="page__desc">
          集合是跨组织的范围来源：成员在范围内，不代表有权访问
          <span v-if="tm.readOnly" class="readonly-tag">只读</span>
        </div>
      </div>
      <div class="page__actions">
        <el-tooltip :content="createDeniedReason" placement="bottom" :disabled="!createDeniedReason">
          <span>
            <el-button size="small" type="primary" :disabled="!canCreate" @click="openCreate">
              新建集合
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </div>

    <PageIntro>
      <template #problem>
        解决“客户要按业务板块、委员会或专班授权，又不想建一个假部门”。
      </template>
      <template #concept>
        集合是一组跨组织的节点，只在授权时作为范围来源；它不改变成员的行政隶属，也可以跨法人。
      </template>
      <template #caution>
        集合不产生穿透授权：跨隔离单元的成员会被过滤并计数；成员为空时按“范围内没有数据”处理，不是“不过滤”。
        成员增删会生成新版本，旧版本快照与下游物化不会自动改写。
      </template>
    </PageIntro>

    <div class="page__body">
      <div class="card collection-card">
        <el-alert
          class="collection-alert"
          type="info"
          :closable="false"
          show-icon
          title="集合不设类型/分类，也不设父集合"
          description="新建时只填编码与名称；成员与规则单独维护。集合永不产生穿透授权，跨隔离单元的成员会被过滤并计数。"
        />

        <el-alert
          v-if="loadError"
          class="collection-alert"
          type="error"
          :closable="false"
          show-icon
          :title="loadError"
        >
          <el-button size="small" text type="primary" @click="load">重试</el-button>
        </el-alert>

        <div v-loading="loading" class="collection-table-wrap">
          <table v-if="rows.length" class="data-table collection-table">
            <thead>
              <tr>
                <th style="width: 200px">编码</th>
                <th>名称</th>
                <th style="width: 100px">成员数</th>
                <th style="width: 130px">当前版本</th>
                <th style="width: 110px">启用状态</th>
                <th style="width: 110px">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="x in pagedRows" :key="x.collection_id">
                <td><code>{{ x.collection_code }}</code></td>
                <td><strong>{{ x.collection_name }}</strong></td>
                <td>{{ x.member_count }}</td>
                <td>
                  v{{ x.current_version }}
                  <span v-if="x.current_version === 0" class="badge badge--amber">未物化</span>
                </td>
                <td>
                  <span class="badge" :class="(x.active ?? x.is_active) ? 'badge--green' : 'badge--gray'">
                    {{ (x.active ?? x.is_active) ? '启用' : '停用' }}
                  </span>
                </td>
                <td>
                  <el-button text type="primary" size="small" @click="openDetail(x)">
                    查看详情
                  </el-button>
                </td>
              </tr>
            </tbody>
          </table>

          <EmptyState
            v-else-if="!loading && !loadError"
            title="还没有定义集合"
            reason="还没有定义集合。如果你的客户需要按“业务板块/委员会”授权，先在这里建一个集合；否则权限只能按组织树配置。"
            next="点右上角「新建集合」，只填编码和名称；成员与规则在创建后单独维护。"
          />

          <PagerBar
            v-model:page="page"
            :total="rows.length"
            :size="pageSize"
            @update:size="onPageSizeChange"
          />
        </div>
      </div>
    </div>

    <!-- 新建集合：只有编码 + 名称（ADR-016 D1 禁止类型/分类字段） -->
    <el-dialog
      v-model="createVisible"
      title="新建集合"
      width="520px"
      :close-on-click-modal="!creating"
    >
      <el-form label-width="96px" label-position="left">
        <el-form-item label="集合编码" required :error="createAttempted ? createCodeError : ''">
          <el-input
            v-model="createForm.collection_code"
            placeholder="如 COL-BOARD-2026"
            maxlength="64"
            show-word-limit
          />
          <div class="field-hint">集合的身份只靠编码与名称，编码建好后不可改</div>
        </el-form-item>
        <el-form-item label="集合名称" required :error="createAttempted ? createNameError : ''">
          <el-input
            v-model="createForm.collection_name"
            placeholder="如 集团战略板块"
            maxlength="200"
            show-word-limit
          />
        </el-form-item>
      </el-form>

      <el-alert
        v-if="createError"
        class="collection-create-error"
        type="error"
        :closable="false"
        show-icon
        :title="createError"
      />

      <div class="collection-hint">
        没有「类型 / 分类」字段：分类属于客户语义，不得进入授权内核。成员与规则在创建后单独维护。
      </div>

      <template #footer>
        <el-button size="small" :disabled="creating" @click="createVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="creating" @click="submitCreate">
          创建
        </el-button>
      </template>
    </el-dialog>

    <!-- 详情抽屉 -->
    <el-drawer v-model="detailVisible" title="集合详情" size="560px" destroy-on-close>
      <div v-if="detailLoading" class="collection-loading">正在加载集合详情…</div>

      <div v-else-if="detailError" class="state-block state-block--error">
        <div class="state-block__title">详情加载失败</div>
        <div class="state-block__desc">{{ detailError }}</div>
      </div>

      <template v-else-if="active">
        <dl class="kv">
          <dt>编码</dt>
          <dd><code>{{ detailCode }}</code></dd>
          <dt>名称</dt>
          <dd>{{ detailName }}</dd>
          <dt>集合 ID</dt>
          <dd><code>{{ detailId }}</code></dd>
          <dt>成员数</dt>
          <dd>{{ memberCount }}</dd>
          <dt>被隔离过滤</dt>
          <dd>{{ filteredOutText }}</dd>
          <dt>当前版本</dt>
          <dd>
            v{{ currentVersion }}
            <span v-if="currentVersion === 0" class="badge badge--amber">未物化</span>
          </dd>
          <dt>启用状态</dt>
          <dd>
            <span class="badge" :class="isActive ? 'badge--green' : 'badge--gray'">
              {{ isActive ? '启用' : '停用' }}
            </span>
          </dd>
          <dt>创建时间</dt>
          <dd>{{ formatDateTime(detailCreatedAt) }}</dd>
        </dl>

        <div class="collection-members">
          <div class="collection-members__head">
            <span class="collection-members__title">成员维护与展开</span>
            <div class="collection-members__actions">
              <el-tooltip
                :content="canCreate ? '' : '历史时点只读，请先回到今天；或缺少 role:update 权限'"
                placement="bottom"
                :disabled="canCreate"
              >
                <span>
                  <el-button
                    size="small"
                    type="primary"
                    :disabled="!canCreate || memberSaving"
                    @click="openAddMembers"
                  >
                    添加成员
                  </el-button>
                </span>
              </el-tooltip>
              <el-button
                size="small"
                :loading="membersLoading"
                :disabled="currentVersion <= 0"
                @click="expandMembers"
              >
                展开成员
              </el-button>
            </div>
          </div>

          <el-alert
            v-if="lastChange"
            class="collection-alert"
            type="success"
            :closable="false"
            show-icon
            :title="`成员变更已生成新版本 v${lastChange.collection_version}，当前成员 ${lastChange.member_count} 个`"
            description="成员变更会生成新版本；判定使用集合版本快照，旧版本不会自动改写。"
          >
            <router-link class="collection-verify-link" to="/sandbox">
              去「AI 沙箱试算」试一次判定
            </router-link>
          </el-alert>

          <div class="collection-hint">
            添加/移除成员属于授权范围变更，不是“立即同步到所有系统”：新版本会先生成，
            下游快照与物化可能有延迟。提交后可到
            <router-link class="collection-verify-link" to="/sandbox">「AI 沙箱试算」</router-link>
            用该集合的范围试一次判定。
          </div>

          <div v-if="currentVersion <= 0" class="collection-hint">
            当前版本为 0（尚未物化），没有可展开的成员；引用该集合的判定会按 DENY 处理。
          </div>
          <div v-else-if="!memberExpansion && !membersError" class="collection-hint">
            展开会按你的可见单元过滤成员，并返回被隔离闸门过滤掉的成员数。
          </div>

          <div v-if="membersError" class="state-block state-block--error">
            <div class="state-block__title">成员展开失败</div>
            <div class="state-block__desc">{{ membersError }}</div>
          </div>

          <template v-else-if="memberExpansion">
            <div class="collection-members__stats">
              <div class="collection-members__stats-line">
                {{ memberStats }}
                <TermTooltip
                  term="上报 / 可见 / 被隔离过滤"
                  definition="上报=集合成员总数；可见=当前身份所属隔离单元内可见的成员；被隔离过滤=属于其它隔离单元的成员（预期行为）。"
                  example="集合里有 7 个成员，你的身份在电厂A隔离单元：3 个可见、4 个属于其它单元被过滤。过滤是隔离策略生效，不是数据丢失。"
                />
              </div>
              <div class="collection-members__stats-hint">
                上报=集合成员总数；可见=当前身份所属隔离单元内可见的成员；被隔离过滤=属于其它隔离单元的成员（预期行为）
              </div>
            </div>

            <el-alert
              v-if="memberExpansion.degraded"
              class="collection-alert"
              type="error"
              :closable="false"
              show-icon
              title="展开降级：按空集处理"
              description="拿不到成员时必须当「范围内为空」，绝不能当「不过滤」。"
            />

            <div
              v-if="memberExpansion.empty || !memberExpansion.org_unit_ids.length"
              class="state-block state-block--empty"
            >
              <div class="state-block__title">可见成员为空</div>
              <div class="state-block__desc">空集 ≠ 不过滤：下游必须按「范围内没有数据」落地。</div>
            </div>

            <div v-else class="collection-ids">
              <span v-for="m in memberRows" :key="m.org_unit_id" class="collection-member">
                <span class="collection-member__text">
                  <strong class="collection-member__name">{{ m.org_name || m.org_unit_id }}</strong>
                  <code
                    v-if="m.org_name"
                    class="collection-id collection-member__code"
                    :title="m.org_unit_id"
                  >{{ m.org_unit_id }}</code>
                </span>
                <el-button
                  link
                  type="danger"
                  size="small"
                  :disabled="!canCreate || memberSaving"
                  @click="removeMember(m.org_unit_id)"
                >
                  移除
                </el-button>
              </span>
            </div>

            <div v-if="memberExpansion.reason" class="collection-hint">
              原因：{{ memberExpansion.reason }}
            </div>
          </template>
        </div>
      </template>
    </el-drawer>

    <!-- 添加成员：从组织树多选，只提交 add；错误 message 原样展示 -->
    <el-dialog
      v-model="addVisible"
      title="添加集合成员"
      width="640px"
      :close-on-click-modal="!addSaving"
      :close-on-press-escape="!addSaving"
      :show-close="!addSaving"
    >
      <el-alert
        v-if="addError"
        class="collection-alert"
        type="error"
        :closable="false"
        show-icon
        :title="addError"
        :description="addErrorCode ? `错误码：${addErrorCode}` : ''"
      />

      <div class="collection-hint">
        点击组织树节点可多选/取消；提交只发送新增成员，不会覆盖既有成员。
        成员变更会生成新版本（成员数与当前版本由后端返回）。
      </div>

      <div class="collection-add-tree">
        <OrgTree
          height="300px"
          multiple
          :checked-ids="addCheckedIds"
          @check="onOrgCheck"
        />
      </div>

      <div class="collection-selected">
        <div class="collection-selected__head">已选 {{ addSelected.length }} 个组织节点</div>
        <div v-if="addSelected.length === 0" class="collection-hint">
          还没有选择节点；至少选一个才能提交。
        </div>
        <div v-else class="collection-selected__tags">
          <el-tag
            v-for="node in addSelected"
            :key="node.org_unit_id"
            closable
            size="small"
            @close="removeSelected(node)"
          >
            {{ node.org_name }}（{{ node.org_unit_id }}）
          </el-tag>
        </div>
      </div>

      <template #footer>
        <el-button size="small" :disabled="addSaving" @click="addVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="addSaving" @click="submitAddMembers">
          添加
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
.collection-card {
  padding: 16px;
}

.collection-alert {
  margin-bottom: 12px;
}

.collection-table-wrap {
  min-height: 120px;
}

.collection-table {
  margin-top: 4px;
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

.collection-members {
  padding-top: 12px;
  border-top: 1px solid #eef0f3;
}

.collection-members__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}

.collection-members__actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.collection-verify-link {
  color: #2563eb;
  text-decoration: underline;
}

.collection-members__title {
  font-size: 13px;
  font-weight: 600;
  color: #111827;
}

.collection-members__stats {
  padding: 8px 12px;
  background: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 8px;
  color: #1e40af;
  font-size: 12px;
  margin-bottom: 10px;
}

.collection-members__stats-line {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.collection-members__stats-hint {
  margin-top: 4px;
  font-size: 11px;
  line-height: 1.5;
  color: #3b82f6;
}

.collection-member__text {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
}

.collection-member__name {
  font-size: 13px;
  color: #111827;
  font-weight: 500;
}

.collection-member__code {
  font-size: 11px;
  color: #9ca3af;
}

.collection-ids {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
}

.collection-member {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.collection-id {
  padding: 2px 8px;
  background: #f8fafc;
  border: 1px solid #e5e7eb;
  border-radius: 4px;
  font-size: 12px;
  color: #374151;
}

.collection-add-tree {
  margin-top: 10px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  overflow: hidden;
}

.collection-selected {
  margin-top: 12px;
}

.collection-selected__head {
  font-size: 12px;
  color: #374151;
  margin-bottom: 6px;
}

.collection-selected__tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.collection-hint {
  font-size: 12px;
  color: #6b7280;
  line-height: 1.6;
  margin-top: 8px;
}

.collection-create-error {
  margin-top: 4px;
}

.collection-loading {
  font-size: 13px;
  color: #6b7280;
}

.field-hint {
  margin-top: 4px;
  font-size: 11px;
  color: #9ca3af;
  line-height: 1.5;
}
</style>
