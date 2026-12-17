<script setup lang="ts">
/**
 * 业务视图（业务只读视图）。
 *
 * 与管理员控制台分开：不展示组织/角色/导入/拒绝规则等管理入口，
 * 只回答三个问题：我是谁、我在哪个组织、我能看哪些组织。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { getOrgTree, getVisibleOrgs, listPersonsPage } from '@/api'
import type { OrgTreeNode } from '@/types'
import { useAuthStore } from '@/stores/auth'
import { useOrgTreeStore } from '@/stores/orgTree'
import { useActAsStore } from '@/stores/actAs'
import { roleDisplayName } from '@/utils/roleName'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'

const auth = useAuthStore()
const orgStore = useOrgTreeStore()
const actAs = useActAsStore()
const nodes = ref<OrgTreeNode[]>([])
const visibleIds = ref<string[]>([])
const primaryOrgId = ref<string | null>(null)
const scopeReason = ref('')
const loading = ref(true)
const error = ref('')

watch(
  () => [auth.me?.party_id, auth.me?.act_as?.party_id],
  () => { void load() }
)

const me = computed(() => auth.me)
const canManage = computed(
  () => auth.can('role:update') || auth.can('org:update') || auth.can('change:execute')
)
const roleNames = computed(() => auth.roles.map((r) => roleDisplayName(r)))
const permissionCount = computed(() => auth.permissions.size)

const visibleNodes = computed(() => {
  if (!visibleIds.value.length) return []
  const set = new Set(visibleIds.value)
  return nodes.value.filter((n) => set.has(n.org_unit_id))
})

const primaryOrg = computed(
  () =>
    nodes.value.find((n) => n.org_unit_id === primaryOrgId.value) ??
    visibleNodes.value[0] ??
    null
)

const roleText = computed(() => roleNames.value.join('、') || '未分配角色')
const scopeText = computed(() => {
  if (scopeReason.value === 'ALL') return '全部组织'
  if (!visibleIds.value.length) return '暂无可见组织'
  return `${visibleIds.value.length} 个组织`
})

async function load(): Promise<void> {
  if (!me.value) return
  loading.value = true
  error.value = ''
  try {
    // 业务视图的 view_code 也从组织视图配置取，不写死 ADMIN。
    const hasView = await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    if (!hasView || !viewCode) {
      visibleIds.value = []
      nodes.value = []
      error.value = orgStore.viewsError
        ? '未获取到组织视图（' + orgStore.viewsError + '）'
        : '未获取到组织视图（视图接口未返回可用视图）；请重新加载'
      scopeReason.value = ''
      return
    }
    const scope = await getVisibleOrgs(me.value.party_id, 'org:read', viewCode)
    visibleIds.value = scope.org_unit_ids ?? []
    scopeReason.value = scope.reason
    if (visibleIds.value.length) {
      const [tree, personsPage] = await Promise.all([
        getOrgTree({ view_code: viewCode, depth: 3 }),
        // 只要"当前用户的主职组织"：按姓名走服务端分页搜索，不拉全量人员
        actAs.isActing
          ? Promise.resolve(null)
          : listPersonsPage({ keyword: me.value.party_name ?? '', page: 1, size: 20 }).catch(() => null)
      ])
      nodes.value = tree.nodes
      primaryOrgId.value =
      primaryOrgId.value = actAs.isActing
        ? auth.me?.act_as?.primary_org_unit_id ?? null
        : personsPage?.items.find((p) => p.party_id === me.value?.party_id)?.primary_org_unit_id ?? null
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    loading.value = false
  }
}

async function reload(): Promise<void> {
  await orgStore.reloadViews()
  await load()
}

onMounted(load)
</script>

<template>
  <section class="workspace">
    <header class="workspace__hero">
      <div>
        <div class="workspace__eyebrow">业务只读视图</div>
        <h1 class="workspace__title">{{ auth.displayName || '当前用户' }}</h1>
        <TimeScopeNotice />
        <p class="workspace__desc">
          面向 HR/内审/管理员；普通员工不登录平台，员工侧通过客户系统嵌入读取。
        </p>
      </div>
      <el-button v-if="canManage" size="small" @click="$router.push('/org')">
        返回管理控制台
      </el-button>
    </header>

    <div class="workspace__grid">
      <article class="card workspace__card">
        <div class="workspace__card-label">我的组织</div>
        <div class="workspace__card-value">{{ primaryOrg?.org_name || '未分配主组织' }}</div>
        <div class="workspace__card-hint">
          {{ primaryOrg ? primaryOrg.org_code : '请联系组织管理员' }}
        </div>
      </article>

      <article class="card workspace__card">
        <div class="workspace__card-label">我的角色</div>
        <div class="workspace__card-value">{{ roleText }}</div>
        <div class="workspace__card-hint">角色变化后权限自动更新</div>
      </article>

      <article class="card workspace__card">
        <div class="workspace__card-label">我的权限</div>
        <div class="workspace__card-value">{{ permissionCount }} 项</div>
        <div class="workspace__card-hint">{{ scopeText }}</div>
      </article>
    </div>

    <article class="card workspace__panel">
      <div class="workspace__panel-head">
        <div>
          <h2>我能看到哪些组织</h2>
          <p>只读视图；不展示管理员的范围配置入口。</p>
        </div>
        <el-tag v-if="scopeReason" size="small" type="info">{{ scopeReason }}</el-tag>
      </div>

      <div v-if="loading" class="workspace__empty">正在加载你的组织范围…</div>
      <div v-else-if="error" class="workspace__empty">
        <el-alert type="warning" :closable="false" show-icon :title="error" />
        <el-button size="small" style="margin-top: 8px" @click="reload">重新加载</el-button>
      </div>
      <div v-else-if="!visibleNodes.length" class="workspace__empty">
        暂无可见组织。请联系组织管理员确认你的任职与角色范围。
      </div>
      <div v-else class="workspace__chips">
        <span v-for="n in visibleNodes" :key="n.org_unit_id" class="workspace__chip">
          {{ n.org_name }}
        </span>
      </div>
    </article>

    <article class="card workspace__panel">
      <div class="workspace__panel-head">
        <div>
          <h2>我的权限明细</h2>
          <p>权限来自角色；具体数据范围由组织归属决定。</p>
        </div>
        <el-button v-if="auth.can('audit:read')" size="small" text type="primary" @click="$router.push('/insights')">
          查看组织看盘
        </el-button>
      </div>
      <div class="workspace__perms">
        <code v-for="p in auth.me?.permissions ?? []" :key="p" class="workspace__perm">{{ p }}</code>
        <span v-if="!auth.me?.permissions?.length" class="workspace__empty">暂无权限</span>
      </div>
    </article>
  </section>
</template>

<style scoped lang="scss">
.workspace {
  flex: 1;
  overflow: auto;
  padding: 24px;
  background: #f6f7f9;
}

.workspace__hero {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  max-width: 1000px;
  margin: 0 auto 16px;
}

.workspace__eyebrow {
  font-size: 12px;
  color: #6b7280;
  letter-spacing: 0.08em;
  text-transform: uppercase;
}

.workspace__title {
  margin: 4px 0;
  font-size: 24px;
  color: #111827;
}

.workspace__desc {
  margin: 0;
  color: #6b7280;
  font-size: 13px;
}

.workspace__grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  max-width: 1000px;
  margin: 0 auto 12px;
}

.workspace__card {
  padding: 16px;
}

.workspace__card-label {
  font-size: 12px;
  color: #6b7280;
}

.workspace__card-value {
  margin: 6px 0 4px;
  font-size: 18px;
  font-weight: 600;
  color: #111827;
}

.workspace__card-hint {
  font-size: 12px;
  color: #9ca3af;
}

.workspace__panel {
  max-width: 1000px;
  margin: 0 auto 12px;
  padding: 16px;
}

.workspace__panel-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;

  h2 {
    margin: 0;
    font-size: 14px;
    color: #111827;
  }

  p {
    margin: 4px 0 0;
    font-size: 12px;
    color: #9ca3af;
  }
}

.workspace__chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.workspace__chip {
  padding: 5px 10px;
  border: 1px solid #dbeafe;
  border-radius: 999px;
  background: #eff6ff;
  color: #1d4ed8;
  font-size: 13px;
}

.workspace__perms {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.workspace__perm {
  padding: 3px 8px;
  border: 1px solid #e5e7eb;
  border-radius: 4px;
  background: #f9fafb;
  font-size: 12px;
  color: #374151;
}

.workspace__empty {
  color: #9ca3af;
  font-size: 13px;
}

@media (max-width: 760px) {
  .workspace__grid {
    grid-template-columns: 1fr;
  }
}
</style>
