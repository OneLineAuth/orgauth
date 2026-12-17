<script setup lang="ts">
/**
 * 管理员「切换查看身份」选择器。
 *
 * 只负责选择与展示：候选由后端按管理员可见范围过滤，切换动作由 actAs store 调后端。
 * 主部门名称用组织树按 ID 映射（authz 不跨 schema 读 org 名称）。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getOrgTree } from '@/api'
import type { ActAsCandidate } from '@/types'
import { useActAsStore } from '@/stores/actAs'
import { useOrgTreeStore } from '@/stores/orgTree'

const open = defineModel<boolean>({ default: false })
const actAs = useActAsStore()
const orgStore = useOrgTreeStore()

const keyword = ref('')
const orgNames = ref<Record<string, string>>({})
const orgLoading = ref(false)
const selecting = ref('')

const filtered = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return actAs.candidates
  return actAs.candidates.filter((c) => {
    const dept = deptName(c.primary_org_unit_id)
    return (
      (c.party_name || '').toLowerCase().includes(kw) ||
      (c.party_id || '').toLowerCase().includes(kw) ||
      dept.toLowerCase().includes(kw)
    )
  })
})

function deptName(id: string | null): string {
  if (!id) return '未分配主部门'
  return orgNames.value[id] || id
}

/** 组织名映射只用于展示，失败时退回组织 ID，不阻断选择。 */
async function loadOrgNames(): Promise<void> {
  if (Object.keys(orgNames.value).length || orgLoading.value) return
  orgLoading.value = true
  try {
    const hasView = await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    if (!hasView || !viewCode) return
    const data = await getOrgTree({ view_code: viewCode, depth: 3 })
    const map: Record<string, string> = {}
    for (const node of data.nodes) map[node.org_unit_id] = node.org_name
    orgNames.value = map
  } catch {
    // 名称是展示增强，取不到不影响切换
  } finally {
    orgLoading.value = false
  }
}

watch(open, (visible) => {
  if (!visible) return
  keyword.value = ''
  void actAs.loadCandidates()
  void loadOrgNames()
})

async function choose(candidate: ActAsCandidate): Promise<void> {
  if (selecting.value) return
  selecting.value = candidate.party_id
  try {
    await actAs.switchTo(candidate.party_id)
    open.value = false
    ElMessage.success(`已切换到 ${candidate.party_name} 的身份`)
    // 代看会影响所有页面的可见范围与默认主体；整页重载确保不残留上一身份的缓存数据。
    window.setTimeout(() => window.location.reload(), 250)
  } catch (e) {
    ElMessage.error((e as Error).message || '切换失败')
  } finally {
    selecting.value = ''
  }
}
</script>

<template>
  <el-dialog
    v-model="open"
    title="切换查看身份"
    width="560px"
    append-to-body
    class="act-as-dialog"
  >
    <p class="act-as__hint">
      以选定人员的真实授权查看系统；不会放大权限。切换只在本浏览器会话内有效。
    </p>
    <el-input
      v-model="keyword"
      clearable
      placeholder="搜索姓名、工号或主部门"
      class="act-as__search"
    >
      <template #prefix>🔍</template>
    </el-input>

    <div v-if="actAs.loading" class="act-as__empty">正在加载可选人员…</div>
    <div v-else-if="actAs.error" class="act-as__empty act-as__empty--error">
      {{ actAs.error }}
    </div>
    <div v-else-if="!filtered.length" class="act-as__empty">
      {{ actAs.candidates.length ? '没有匹配的人员' : '当前管理员没有可选的人员' }}
    </div>

    <ul v-else class="act-as__list">
      <li
        v-for="c in filtered"
        :key="c.party_id"
        class="act-as__item"
        :class="{ 'is-loading': selecting === c.party_id }"
        @click="choose(c)"
      >
        <span class="act-as__avatar">{{ (c.party_name || '?').slice(0, 1) }}</span>
        <span class="act-as__main">
          <span class="act-as__name">{{ c.party_name }}</span>
          <span class="act-as__dept">{{ deptName(c.primary_org_unit_id) }}</span>
        </span>
        <span class="act-as__count">任职 {{ c.assignment_count }}</span>
        <span class="act-as__action">
          {{ selecting === c.party_id ? '切换中…' : '以此身份查看' }}
        </span>
      </li>
    </ul>

    <template #footer>
      <el-button @click="open = false">取消</el-button>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
.act-as__hint {
  margin: 0 0 12px;
  color: #6b7280;
  font-size: 12px;
  line-height: 1.6;
}

.act-as__search {
  margin-bottom: 10px;
}

.act-as__list {
  max-height: 380px;
  margin: 0;
  padding: 0;
  overflow: auto;
  list-style: none;
  border: 1px solid #eef0f3;
  border-radius: 8px;
}

.act-as__item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  cursor: pointer;
  border-bottom: 1px solid #f3f4f6;

  &:last-child {
    border-bottom: none;
  }

  &:hover {
    background: #f8fafc;
  }

  &.is-loading {
    opacity: 0.6;
    cursor: progress;
  }
}

.act-as__avatar {
  flex: none;
  width: 30px;
  height: 30px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: #dbeafe;
  color: #1d4ed8;
  font-size: 13px;
  font-weight: 600;
}

.act-as__main {
  display: flex;
  flex-direction: column;
  min-width: 0;
  flex: 1;
}

.act-as__name {
  color: #111827;
  font-size: 13px;
  font-weight: 600;
}

.act-as__dept {
  margin-top: 2px;
  color: #9ca3af;
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.act-as__count {
  flex: none;
  padding: 2px 6px;
  border-radius: 4px;
  background: #f3f4f6;
  color: #6b7280;
  font-size: 11px;
}

.act-as__action {
  flex: none;
  color: #1d4ed8;
  font-size: 12px;
}

.act-as__empty {
  padding: 28px 0;
  text-align: center;
  color: #9ca3af;
  font-size: 13px;
}

.act-as__empty--error {
  color: #b91c1c;
}
</style>
