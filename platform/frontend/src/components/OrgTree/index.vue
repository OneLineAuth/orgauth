<script setup lang="ts">
/**
 * OrgTree —— 万级节点组织树（虚拟滚动自研，不用 el-tree）
 *
 * 契约 §2：后端返回**扁平节点列表**（12 字段），本组件：
 *   1) 从 store 取扁平节点，按 parent_id 摊平成"当前展开路径"的一维数组；
 *   2) 只用固定行高切片渲染视口内的 ~30 行；
 *   3) 展开时若 `has_children` 且子级未加载，则按 parent_id + depth=1 懒加载。
 *
 * 为什么固定行高（48px）而不是动态测量：
 *   万级树下展开/收起会批量改变行位置，动态测量会引发滚动锚点跳变与大量 reflow；
 *   名称允许换行到 2 行（并保留完整名称的 title 悬浮），编码单独一行，
 *   固定行高换取几何稳定性，同时不再把名称截成"集团综…"这种无法识别的样子。
 *
 * 三态样式（契约 §2 lifecycle_status）：
 *   NORMAL 正常 / FROZEN 冻结（❄）/ DISSOLVED 撤销（虚线 + 删除线）
 *   record_status=PLANNED 额外标注"计划态"，is_readonly=true 显示锁。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { OrgTreeNode, ViewCode } from '@/types'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { useOrgTreeStore } from '@/stores/orgTree'

interface Props {
  /** 当前视图；不传则由 store 从 org-views 接口解析默认值 */
  viewCode?: ViewCode | null
  selectedId?: string | null
  height?: string
  rowHeight?: number
  /** 是否懒加载子级（契约 §2 支持 parent_id，万级场景必须开） */
  lazy?: boolean
  /** 只读选择器模式（变更向导里选源/选目标时不需要展开按钮以外的交互） */
  dense?: boolean
  /** 多选模式：行首出现复选框，点击行切换选中（集合成员增删用） */
  multiple?: boolean
  /** 多选模式下由父组件受控的已选节点 id */
  checkedIds?: string[]
  /** 是否显示右上角视图切换（下拉选择器场景固定当前视图，传 false） */
  showViewSelect?: boolean
  /** 是否显示关键字搜索框（默认显示；搜索会保留完整上级路径并高亮命中） */
  searchable?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  viewCode: null,
  selectedId: null,
  height: '100%',
  rowHeight: 48,
  lazy: true,
  dense: false,
  multiple: false,
  checkedIds: () => [],
  showViewSelect: true,
  searchable: true
})

const emit = defineEmits<{
  (e: 'select', node: OrgTreeNode): void
  (e: 'check', node: OrgTreeNode, checked: boolean): void
  (e: 'update:viewCode', v: ViewCode): void
  (e: 'loaded', total: number): void
}>()

const tm = useTimeMachineStore()
const orgStore = useOrgTreeStore()

const OVERSCAN = 8
const ROW_H = computed(() => props.rowHeight)

const expanded = ref<Set<string>>(new Set())
const keyword = ref('')
let searchTimer: ReturnType<typeof setTimeout> | null = null

const scrollEl = ref<HTMLElement | null>(null)
const scrollTop = ref(0)
const viewportH = ref(480)

// ---------------------------------------------------------------- 摊平
interface FlatRow {
  key: string
  node: OrgTreeNode
  depth: number
  hasChildren: boolean
  isExpanded: boolean
}

function childrenById(id: string): OrgTreeNode[] {
  return orgStore.childrenOf(id)
}

function flatten(): FlatRow[] {
  const out: FlatRow[] = []
  const walk = (list: OrgTreeNode[], depth: number) => {
    for (const n of list) {
      const exp = expanded.value.has(n.org_unit_id)
      out.push({
        key: n.org_unit_id,
        node: n,
        depth,
        hasChildren: n.has_children,
        isExpanded: exp
      })
      if (exp && n.has_children) {
        const kids = childrenById(n.org_unit_id)
        if (kids.length) walk(kids, depth + 1)
      }
    }
  }
  walk(orgStore.roots, 0)
  return out
}

/** 搜索：命中节点 + 已加载的祖先链，命中时忽略折叠 */
function searchRows(kw: string): FlatRow[] {
  const q = kw.toLowerCase()
  const hit = new Set<string>()
  for (const n of orgStore.nodes) {
    if (n.org_name.toLowerCase().includes(q) || n.org_code.toLowerCase().includes(q)) {
      hit.add(n.org_unit_id)
      let p = n.parent_id
      let guard = 0
      while (p && guard < 64) {
        hit.add(p)
        p = orgStore.findNode(p)?.parent_id ?? null
        guard += 1
      }
    }
  }
  const out: FlatRow[] = []
  const walk = (list: OrgTreeNode[], depth: number) => {
    for (const n of list) {
      if (!hit.has(n.org_unit_id)) continue
      out.push({
        key: n.org_unit_id,
        node: n,
        depth,
        hasChildren: n.has_children,
        isExpanded: true
      })
      if (n.has_children) walk(childrenById(n.org_unit_id), depth + 1)
    }
  }
  walk(orgStore.roots, 0)
  return out
}

const rows = computed<FlatRow[]>(() => {
  const kw = keyword.value.trim()
  return kw ? searchRows(kw) : flatten()
})

const totalHeight = computed(() => rows.value.length * ROW_H.value)

// ---------------------------------------------------------------- 虚拟切片
const startIndex = computed(() =>
  Math.max(0, Math.floor(scrollTop.value / ROW_H.value) - OVERSCAN)
)
const endIndex = computed(() =>
  Math.min(rows.value.length, Math.ceil((scrollTop.value + viewportH.value) / ROW_H.value) + OVERSCAN)
)
const visibleRows = computed(() => rows.value.slice(startIndex.value, endIndex.value))
const offsetY = computed(() => startIndex.value * ROW_H.value)

/**
 * 滚动提示：内容超出视口时给底部/顶部渐变遮罩。
 * 只靠一条瘦滚动条不够——用户会以为“树就这些”（虚机实测反馈）。
 */
const hasMoreBelow = computed(
  () => totalHeight.value - scrollTop.value - viewportH.value > 1
)
const hasMoreAbove = computed(() => scrollTop.value > 1)

function onScroll(e: Event): void {
  scrollTop.value = (e.target as HTMLElement).scrollTop
}

function measure(): void {
  if (scrollEl.value) {
    viewportH.value = scrollEl.value.clientHeight || 480
    scrollTop.value = scrollEl.value.scrollTop
  }
}

function scrollToIndex(index: number): void {
  if (!scrollEl.value) return
  const top = index * ROW_H.value
  const bottom = top + ROW_H.value
  const viewTop = scrollEl.value.scrollTop
  const viewBottom = viewTop + viewportH.value
  if (top < viewTop) scrollEl.value.scrollTop = top
  else if (bottom > viewBottom) scrollEl.value.scrollTop = bottom - viewportH.value
}

function scrollToNode(id: string): void {
  const idx = rows.value.findIndex((r) => r.node.org_unit_id === id)
  if (idx >= 0) scrollToIndex(idx)
}

// ---------------------------------------------------------------- 加载
/**
 * 初始只展开第一个根节点，并按需懒加载它的直接子级。
 *
 * <p>不预展开全部根/全部层级：30+ 节点一次铺满，面板里只看得见前几行，
 * 用户会误以为“树就这么大”。其余层级一律由展开箭头逐级懒加载，
 * 因此“已加载 N 个节点”不再等于“一次渲染 N 行”。</p>
 */
async function expandInitialRoot(): Promise<void> {
  const first = orgStore.roots[0]
  expanded.value = new Set(first ? [first.org_unit_id] : [])
  if (first?.has_children && childrenById(first.org_unit_id).length === 0) {
    await orgStore.loadChildren(first.org_unit_id)
  }
}

async function loadTree(force = true): Promise<void> {
  if (!orgStore.viewsReady) {
    const ok = await orgStore.ensureView()
    if (!ok) return
  }
  await orgStore.load(props.viewCode, force)
  if (orgStore.error) return
  // 默认展开根节点的第一层，避免一进来只有 2 行
  await expandInitialRoot()
  emit('loaded', orgStore.total)
  await nextTick()
  measure()
}

async function toggle(node: OrgTreeNode): Promise<void> {
  if (!node.has_children) return
  if (props.lazy && childrenById(node.org_unit_id).length === 0) {
    await orgStore.loadChildren(node.org_unit_id)
  }
  const next = new Set(expanded.value)
  if (next.has(node.org_unit_id)) next.delete(node.org_unit_id)
  else next.add(node.org_unit_id)
  expanded.value = next
}

function isChecked(id: string): boolean {
  return props.checkedIds.includes(id)
}

function onCheck(node: OrgTreeNode): void {
  emit('check', node, !isChecked(node.org_unit_id))
}

function onRowClick(row: FlatRow): void {
  emit('select', row.node)
  // 多选模式：整行点击等价于勾选，降低小屏下点复选框的难度
  if (props.multiple) onCheck(row.node)
}

function onViewChange(v: ViewCode): void {
  emit('update:viewCode', v)
  void orgStore.load(v, true).then(async () => {
    await expandInitialRoot()
    void nextTick(measure)
  })
}

/** 键盘上下移动选中项（无障碍 & 高频操作） */
function onKeydown(e: KeyboardEvent): void {
  const idx = rows.value.findIndex((r) => r.node.org_unit_id === props.selectedId)
  if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
    e.preventDefault()
    const nextIdx =
      e.key === 'ArrowDown'
        ? Math.min(rows.value.length - 1, idx + 1)
        : Math.max(0, idx - 1)
    const row = rows.value[nextIdx]
    if (row) {
      emit('select', row.node)
      scrollToIndex(nextIdx)
    }
  } else if (e.key === 'ArrowRight' && idx >= 0) {
    const row = rows.value[idx]
    if (row?.hasChildren && !row.isExpanded) void toggle(row.node)
  } else if (e.key === 'ArrowLeft' && idx >= 0) {
    const row = rows.value[idx]
    if (row?.hasChildren && row.isExpanded) void toggle(row.node)
  }
}

defineExpose({ scrollToNode, reload: loadTree, rows })

// ---------------------------------------------------------------- 联动
watch(
  () => tm.contextVersion,
  () => void loadTree(true)
)

watch(
  () => orgStore.version,
  () => {
    // 子级加载完成或其它组件重载：保持展开集，只重算切片
    void nextTick(measure)
  }
)

watch(
  () => props.selectedId,
  (id) => {
    if (id) void nextTick(() => scrollToNode(id))
  }
)

/**
 * 关键字筛选走服务端“命中 + 祖先链”查询：
 * 只加载匹配路径，不再要求用户先把整棵万级树展开，也避免两个同名部门无法区分。
 */
watch(keyword, (value) => {
  if (searchTimer) {
    clearTimeout(searchTimer)
    searchTimer = null
  }
  const kw = value.trim()
  if (!kw) return
  searchTimer = setTimeout(() => {
    searchTimer = null
    void orgStore.search(kw)
  }, 250)
})

let ro: ResizeObserver | null = null

function attachObserver(): void {
  if (ro || typeof ResizeObserver === 'undefined' || !scrollEl.value) return
  ro = new ResizeObserver(measure)
  ro.observe(scrollEl.value)
}

onMounted(async () => {
  // 先解析该租户可用视图：没有视图时直接空状态，不请求 org-tree
  const ok = await orgStore.ensureView()
  if (!ok) return
  await nextTick()
  measure()
  attachObserver()
  if (props.viewCode && props.viewCode !== orgStore.viewCode) {
    // 弹窗选择器可能指定了与页面不同的当前视图；不能沿用 store 里另一个视图的节点。
    void loadTree(true)
  } else if (orgStore.nodes.length > 0) {
    await expandInitialRoot()
    void nextTick(measure)
  } else {
    void loadTree(true)
  }
})

onBeforeUnmount(() => {
  ro?.disconnect()
  ro = null
  if (searchTimer) {
    clearTimeout(searchTimer)
    searchTimer = null
  }
})

const rowClass = (n: OrgTreeNode) => [
  `is-${n.lifecycle_status.toLowerCase()}`,
  n.org_nature === 'VIRTUAL' ? 'is-virtual' : '',
  n.record_status === 'PLANNED' ? 'is-planned' : ''
]

const statusBadge = (n: OrgTreeNode): string =>
  n.lifecycle_status === 'FROZEN'
    ? '❄ 冻结'
    : n.lifecycle_status === 'DISSOLVED'
      ? '已撤销'
      : n.record_status === 'PLANNED'
        ? '计划态'
        : ''

/* ------------------------------------------------------------------ 搜索展示 */

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/** 命中片段套 <mark>；未搜索时原样转义，绝不把组织名当 HTML。 */
function highlight(text: string): string {
  const q = keyword.value.trim()
  if (!q) return escapeHtml(text)
  const lower = text.toLowerCase()
  const needle = q.toLowerCase()
  let cursor = 0
  let html = ''
  let index = lower.indexOf(needle)
  while (index >= 0) {
    html += escapeHtml(text.slice(cursor, index))
    html += `<mark class="org-tree__hit">${escapeHtml(text.slice(index, index + q.length))}</mark>`
    cursor = index + q.length
    index = lower.indexOf(needle, cursor)
  }
  return html + escapeHtml(text.slice(cursor))
}

function isHit(node: OrgTreeNode): boolean {
  const q = keyword.value.trim().toLowerCase()
  if (!q) return false
  return node.org_name.toLowerCase().includes(q) || node.org_code.toLowerCase().includes(q)
}

/**
 * 搜索态显示“父 / 父 / 当前”的完整路径。
 * 两个同名“运行部”只有把上级路径摆在行里才能区分；祖先由后端搜索一并返回。
 */
function pathLabel(node: OrgTreeNode): string {
  const chain = orgStore.breadcrumb(node.org_unit_id)
  if (!chain.length) return node.org_code
  return chain.map((n) => n.org_name).join(' / ')
}

/** 视图下拉只展示后端配置且启用的视图（GET /api/v1/org-views）。 */
const viewOptions = computed(() => orgStore.availableViews)
const showEmpty = computed(() => orgStore.viewsReady && !orgStore.hasViews)
</script>

<template>
  <div class="org-tree">
    <div
      v-if="!props.dense && (props.showViewSelect || props.searchable) && orgStore.hasViews"
      class="org-tree__toolbar"
    >
      <el-select
        v-if="props.showViewSelect"
        :model-value="props.viewCode ?? ''"
        size="small"
        class="org-tree__view"
        @change="onViewChange"
      >
        <el-option v-for="o in viewOptions" :key="o.value" :label="o.label" :value="o.value" />
      </el-select>
      <el-input
        v-if="props.searchable"
        v-model="keyword"
        size="small"
        placeholder="搜索部门名称/编码"
        clearable
        class="org-tree__search"
      />
    </div>

    <div v-if="!orgStore.viewsReady" class="org-tree__loading">正在读取可用视图…</div>

    <!-- 该租户没有任何可用视图：明确空状态，绝不发 org-tree 请求（否则后端 400 → “网络异常”） -->
    <div v-else-if="showEmpty" class="state-block state-block--empty org-tree__no-view">
      <div class="state-block__title">该租户还没有配置组织视图</div>
      <div class="state-block__desc">
        请联系管理员在「组织架构 → 视图管理」中至少启用一个组织视图后再访问。
      </div>
    </div>

    <template v-else>
      <!--
        2026-11-19：删除树上方的元信息行（「当前显示 N 行 · 已加载 M 个节点」
        「点箭头继续展开」）。它属于调试信息，窄侧栏下会挤成两行且随展开不断跳动。
        操作提示改为滚动区 title 悬浮显示，不占版面；历史/加载状态由顶部横幅与骨架屏表达。
      -->

      <!-- 骨架屏：120ms 延迟 + 最短 200ms 由 store 控制，避免拖动时间轴时闪烁 -->
      <div v-if="tm.skeleton && rows.length === 0" class="org-tree__skeleton">
        <div v-for="i in 8" :key="i" class="org-tree__skeleton-row" :style="{ width: `${90 - i * 6}%` }" />
      </div>

      <!-- 错误态：错误码 + trace_id 由上层 toast/页面统一展示，这里给最简重试 -->
      <div v-else-if="orgStore.error" class="state-block state-block--error">
        <div class="state-block__title">组织树加载失败</div>
        <div class="state-block__desc">{{ orgStore.error }}</div>
        <el-button size="small" @click="loadTree(true)">重试</el-button>
      </div>

      <div v-else-if="!tm.loading && rows.length === 0" class="state-block state-block--empty">
        <!-- 2026-11-19：历史时点空树必须明确说“该时点还没有组织数据”，
             否则用户会怀疑时光机没生效（虚机实测：以为仍显示今天的树）。 -->
        <div class="state-block__title">
          {{ keyword ? '没有匹配的部门' : '该时点还没有组织数据' }}
        </div>
        <div class="state-block__desc">
          {{ keyword ? '试试部门编码，或清空搜索条件' : '确认视图是否正确；可点时间轴「回到今天」查看当前组织' }}
        </div>
        <el-button v-if="keyword" size="small" @click="keyword = ''">清空搜索</el-button>
      </div>

      <!--
        明确的滚动区域：max-height 由 height prop 决定（弹窗传 60vh，左侧树传 100%），
        overflow-y 常显并配底部/顶部渐变遮罩。面板内部滚动，外部绝不撑破布局。
      -->
      <div class="org-tree__scroll-wrap">
        <div
          ref="scrollEl"
          class="org-tree__scroll"
          :style="{ maxHeight: props.height }"
          role="tree"
          tabindex="0"
          title="点箭头可展开下级；面板内滚动查看更多"
          @scroll.passive="onScroll"
          @keydown="onKeydown"
        >
      <div class="org-tree__phantom" :style="{ height: `${totalHeight}px` }">
        <div class="org-tree__window" :style="{ transform: `translateY(${offsetY}px)` }">
          <div
            v-for="row in visibleRows"
            :key="row.key"
            class="org-tree__row"
            :class="[
              rowClass(row.node),
              {
                'is-selected': row.node.org_unit_id === props.selectedId,
                'is-hit': !!keyword.trim() && isHit(row.node)
              }
            ]"
            :style="{ height: `${ROW_H}px`, paddingLeft: `${row.depth * 16 + 8}px` }"
            role="treeitem"
            :aria-expanded="row.hasChildren ? row.isExpanded : undefined"
            :aria-selected="row.node.org_unit_id === props.selectedId"
            :title="`${pathLabel(row.node)}（${row.node.org_code}）`"
            @click="onRowClick(row)"
          >
            <span v-for="d in row.depth" :key="d" class="org-tree__guide" />

            <el-checkbox
              v-if="props.multiple"
              class="org-tree__check"
              :model-value="isChecked(row.node.org_unit_id)"
              :disabled="row.node.is_readonly"
              @click.stop
              @change="onCheck(row.node)"
            />

            <!-- 展开箭头：点这里才懒加载子级；整行点击只负责“选中/导航”。 -->
            <span
              class="org-tree__caret"
              :class="{
                'is-open': row.isExpanded,
                'is-hidden': !row.hasChildren,
                'is-loading': orgStore.loadingChildren.has(row.node.org_unit_id)
              }"
              role="button"
              :aria-label="row.isExpanded ? '收起子级' : '展开并加载子级'"
              :title="row.isExpanded ? '收起子级' : '展开子级（按需加载）'"
              @click.stop="toggle(row.node)"
            >
              {{ row.isExpanded ? '▾' : '▸' }}
            </span>

            <span class="org-tree__icon">{{ row.node.org_nature === 'VIRTUAL' ? '🏛' : '▦' }}</span>
            <span class="org-tree__body">
              <span class="org-tree__name" v-html="highlight(row.node.org_name)" />
              <span
                class="org-tree__code"
                :class="{ 'org-tree__code--path': !!keyword.trim() }"
                :title="keyword.trim() ? pathLabel(row.node) : row.node.org_code"
              >
                {{ keyword.trim() ? pathLabel(row.node) : row.node.org_code }}
              </span>
            </span>

            <span v-if="statusBadge(row.node)" class="org-tree__badge">
              {{ statusBadge(row.node) }}
            </span>
            <span v-if="row.node.position_count > 0" class="org-tree__count">
              {{ row.node.position_count }}
            </span>
            <span v-if="row.node.is_readonly" class="org-tree__lock" title="该节点在当前时点为只读">🔒</span>
            <span
              v-if="orgStore.loadingChildren.has(row.node.org_unit_id)"
              class="org-tree__spin"
            >
              …
            </span>
          </div>
        </div>
      </div>
        </div>
        <!-- 渐变遮罩：明确告诉用户“上面/下面还有内容”，不是树就这么点 -->
        <div v-if="hasMoreAbove" class="org-tree__fade org-tree__fade--top" aria-hidden="true" />
        <div v-if="hasMoreBelow" class="org-tree__fade org-tree__fade--bottom" aria-hidden="true" />
      </div>
    </template>
  </div>
</template>

<style scoped lang="scss">
.org-tree {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: #fff;
}

.org-tree__toolbar {
  display: flex;
  gap: 8px;
  padding: 12px;
  border-bottom: 1px solid #eef0f3;
}

.org-tree__view {
  width: 116px;
  flex: none;
}

.org-tree__loading {
  padding: 12px;
  font-size: 12px;
  color: #6b7280;
}

.org-tree__no-view {
  margin: 12px;
}

.org-tree__search {
  flex: 1;
  min-width: 0;
}

.org-tree__skeleton {
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.org-tree__skeleton-row {
  height: 12px;
  border-radius: 4px;
  background: linear-gradient(90deg, #f1f5f9 25%, #e2e8f0 37%, #f1f5f9 63%);
  background-size: 400% 100%;
  animation: orgauth-shimmer 1.4s ease infinite;
}

@keyframes orgauth-shimmer {
  0% {
    background-position: 100% 50%;
  }
  100% {
    background-position: 0 50%;
  }
}

.org-tree__scroll-wrap {
  position: relative;
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

/*
 * 明确的滚动区域：max-height 由 height prop 决定（弹窗 60vh / 左树 100%），
 * overflow-y: scroll + 常显滚动条槽，避免“固定高度内滚动看起来像就这些”。
 */
.org-tree__scroll {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: scroll;
  overflow-x: hidden;
  scrollbar-gutter: stable;
  scrollbar-width: thin;
  scrollbar-color: #c1c7d0 #f3f4f6;
  outline: none;

  &::-webkit-scrollbar {
    width: 10px;
  }
  &::-webkit-scrollbar-track {
    background: #f3f4f6;
  }
  &::-webkit-scrollbar-thumb {
    background: #c1c7d0;
    border-radius: 6px;
    border: 2px solid #f3f4f6;
  }
  &::-webkit-scrollbar-thumb:hover {
    background: #9aa3af;
  }
}

/* 渐变遮罩：上下还有内容时给出视觉提示（不挡点击） */
.org-tree__fade {
  position: absolute;
  left: 0;
  right: 10px;
  height: 22px;
  pointer-events: none;
  z-index: 2;
}

.org-tree__fade--top {
  top: 0;
  background: linear-gradient(to bottom, rgba(255, 255, 255, 0.98) 10%, rgba(255, 255, 255, 0));
}

.org-tree__fade--bottom {
  bottom: 0;
  background: linear-gradient(to top, rgba(255, 255, 255, 0.98) 10%, rgba(255, 255, 255, 0));
}

.org-tree__phantom {
  position: relative;
  width: 100%;
}

.org-tree__window {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  /* transform 触发合成层，不触发布局 —— 虚拟滚动的关键性能点 */
  will-change: transform;
}

.org-tree__row {
  display: flex;
  align-items: center;
  gap: 4px;
  padding-right: 8px;
  font-size: 13px;
  color: #374151;
  cursor: pointer;
  border-radius: 4px;
  box-sizing: border-box;
  white-space: nowrap;
  overflow: hidden;
  padding-top: 2px;
  padding-bottom: 2px;

  &:hover {
    background: #f8fafc;
  }
  &.is-selected {
    background: #eff6ff;
    color: #1d4ed8;
    font-weight: 500;
  }
  &.is-hit {
    background: #fffbeb;
  }
  &.is-hit.is-selected {
    background: #eff6ff;
  }
  &.is-frozen {
    background: #f8fafc;
    color: #6b7280;
  }
  &.is-dissolved {
    color: #9ca3af;
    border-left: 2px dashed #d1d5db;
    .org-tree__name {
      text-decoration: line-through;
      text-decoration-color: #d1d5db;
    }
  }
  &.is-virtual {
    color: #7e22ce;
    .org-tree__name {
      font-style: italic;
    }
  }
  &.is-planned .org-tree__name::after {
    content: '（计划）';
    font-size: 11px;
    color: #6b7280;
  }
}

.org-tree__check {
  flex: none;
  margin-right: 2px;

  :deep(.el-checkbox__label) {
    display: none;
  }
}

.org-tree__guide {
  width: 14px;
  height: 100%;
  border-left: 1px dashed #e5e7eb;
  margin-left: 2px;
  flex: none;
}

.org-tree__caret {
  width: 20px;
  height: 20px;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 4px;
  color: #6b7280;
  font-size: 12px;
  cursor: pointer;
  user-select: none;

  &:hover {
    background: #e5e7eb;
    color: #1d4ed8;
  }

  &.is-open {
    color: #1d4ed8;
  }

  &.is-hidden {
    visibility: hidden;
  }

  &.is-loading {
    color: #2563eb;
    animation: orgauth-spin 1s linear infinite;
  }
}

@keyframes orgauth-spin {
  to {
    transform: rotate(180deg);
  }
}

.org-tree__icon {
  flex: none;
  color: #9ca3af;
  font-size: 12px;
}

.org-tree__body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 1px;
}

/*
 * 名称最多 2 行、按词断行：宁可多占一行，也不省略成"集团综…"。
 * 完整名称同时由行级 title 悬浮兜底（见模板 :title）。
 */
.org-tree__name {
  display: -webkit-box;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
  overflow: hidden;
  line-height: 15px;
  max-height: 30px;
  white-space: normal;
  word-break: break-word;
  overflow-wrap: anywhere;
}

/* 编码单独一行：宽度不够时只省略编码，不牺牲名称可读性 */
.org-tree__code {
  color: #9ca3af;
  font-size: 10px;
  line-height: 12px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 搜索态这一行改显示“完整上级路径”，两个同名部门据此区分 */
.org-tree__code--path {
  color: #6b7280;
  font-size: 11px;
}

.org-tree__hit {
  padding: 0 1px;
  border-radius: 2px;
  background: #fde68a;
  color: #92400e;
  font-weight: 600;
}

.org-tree__badge {
  margin-left: auto;
  flex: none;
  font-size: 11px;
  padding: 0 6px;
  border-radius: 999px;
  background: #e0f2fe;
  color: #0369a1;
}

.org-tree__count {
  flex: none;
  font-size: 11px;
  color: #9ca3af;
}

.org-tree__lock {
  flex: none;
  font-size: 10px;
}

.org-tree__spin {
  color: #2563eb;
  font-size: 12px;
}
</style>
