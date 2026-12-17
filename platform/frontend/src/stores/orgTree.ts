/**
 * 组织树数据 Store
 *
 * 契约 §2：后端返回**扁平节点列表**（12 字段），前端按 parent_id 建索引。
 * 这里做三件事：
 *  1) 请求合并：并发组件共享同一个在途 Promise，一次时点切换只打一次网络；
 *  2) 建索引：id → 节点、parent_id → 子节点列表（万级节点下避免每次 O(n) 过滤）；
 *  3) 懒加载：展开时按 parent_id + depth=1 拉子级，用 has_children 判断有没有子级。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import type { OrgTreeNode, OrgView, ViewCode } from '@/types'
import { getOrgTree, listOrgViews } from '@/api/org'
import { currentTimeParams } from '@/utils/timeParams'
import { useTimeMachineStore } from './timeMachine'
import { useAuthStore } from './auth'

export interface OrgViewOption {
  value: ViewCode
  label: string
}

export const useOrgTreeStore = defineStore('orgTree', () => {
  const tm = useTimeMachineStore()
  const auth = useAuthStore()

  /**
   * 当前视图。null = 尚未解析，或该租户确实没有启用视图。
   *
   * 视图数据唯一来源：`GET /api/v1/org-views`（view_code + view_name + is_active）。
   * 前端**不写死**任何编码或中文标签；显示名一律用后端 view_name。
   */
  const viewCode = ref<ViewCode | null>(null)
  /** 视图列表是否已解析完成（区分"还没取到"与"确实没有视图"） */
  const viewsReady = ref(false)
  const viewsFetched = ref(false)
  const viewsError = ref<string | null>(null)
  /** 后端返回的全部视图（含已停用；下拉只展示启用项） */
  const views = ref<OrgView[]>([])

  /** 该租户当前启用的视图（下拉框、组织树查询的唯一选项来源） */
  const availableViews = computed<OrgViewOption[]>(() =>
    views.value
      .filter((v) => v.is_active)
      .map((v) => ({
        value: v.view_code,
        label: v.view_name || v.view_code
      }))
  )

  const hasViews = computed(() => availableViews.value.length > 0)

  /**
   * 拉取视图定义。失败时退回登录响应里的 views 缓存（仅名称/编码，不含启停），
   * 不让组织架构页因为一次列表请求失败就误报“没有配置视图”。
   */
  /** 并发去重：ensureView 与 act-as 刷新共享同一次在途拉取。 */
  let viewsInflight: Promise<void> | null = null

  async function fetchViews(force = false): Promise<void> {
    if (viewsInflight) return viewsInflight
    if (viewsFetched.value && !force) return
    viewsFetched.value = true
    viewsInflight = (async () => {
      try {
        views.value = await listOrgViews(false)
        viewsError.value = null
      } catch (e) {
        viewsError.value = (e as Error).message
        if (!views.value.length && auth.views.length) {
          views.value = auth.views.map((v) => ({
            view_code: v.view_code,
            view_name: v.view_name,
            is_active: true,
            allowed_org_natures: [],
            membership_carrier: 'ASSIGNMENT',
            participates_in_legal_reporting: false
          }))
        }
      } finally {
        viewsInflight = null
      }
    })()
    return viewsInflight
  }

  /**
   * 解析当前租户的默认视图：
   *   1) 已选中的视图仍在启用列表 → 保留（用户切换后不来回跳）；
   *   2) 否则取后端返回的第一个启用视图（后端 ORDER BY view_code）。
   *
   * 视图列表为空时返回 false，调用方必须展示空状态，**不得**再发 org-tree 请求。
   */
  async function ensureView(): Promise<boolean> {
    await fetchViews(false)
    viewsReady.value = true

    const list = availableViews.value
    if (!list.length) {
      viewCode.value = null
      return false
    }
    const current = viewCode.value
    if (current && list.some((v) => v.value === current)) return true
    viewCode.value = list[0].value
    return true
  }

  /**
   * 强制刷新视图列表（新建/停用视图后调用），可指定要选中的视图。
   * 返回 false 表示刷新后没有任何启用视图。
   */
  async function reloadViews(preferred?: ViewCode | null): Promise<boolean> {
    await fetchViews(true)
    viewsReady.value = true
    if (preferred && availableViews.value.some((v) => v.value === preferred)) {
      viewCode.value = preferred
      return true
    }
    return ensureView()
  }
  /** 已加载的扁平节点（根 + 被展开过的子级） */
  const nodes = ref<OrgTreeNode[]>([])
  const policyVersion = ref(0)
  const error = ref<string | null>(null)
  /** 数据版本号：组件 watch 它来重建展开状态 */
  const version = ref(0)
  const loadingChildren = ref<Set<string>>(new Set())
  /** 关键字搜索在途标记；搜索结果只合并命中路径，不替换整棵树。 */
  const searching = ref(false)

  let inflight: Promise<void> | null = null
  let childCtrl: AbortController | null = null
  let searchCtrl: AbortController | null = null
  let searchSeq = 0

  const byId = computed(() => {
    const map = new Map<string, OrgTreeNode>()
    for (const n of nodes.value) map.set(n.org_unit_id, n)
    return map
  })

  /** parent_id → 子节点（保持后端顺序） */
  const childrenMap = computed(() => {
    const map = new Map<string | null, OrgTreeNode[]>()
    for (const n of nodes.value) {
      const key = n.parent_id ?? null
      const arr = map.get(key)
      if (arr) arr.push(n)
      else map.set(key, [n])
    }
    return map
  })

  const roots = computed(() => childrenMap.value.get(null) ?? [])
  const total = computed(() => nodes.value.length)

  function childrenOf(parentId: string | null): OrgTreeNode[] {
    return childrenMap.value.get(parentId) ?? []
  }

  function findNode(id: string | null | undefined): OrgTreeNode | null {
    if (!id) return null
    return byId.value.get(id) ?? null
  }

  /** 面包屑：根 → 当前（只对已加载节点可用；未加载的祖先需要先展开） */
  function breadcrumb(id: string | null): OrgTreeNode[] {
    const out: OrgTreeNode[] = []
    let cur = findNode(id)
    let guard = 0
    while (cur && guard < 64) {
      out.unshift(cur)
      cur = findNode(cur.parent_id)
      guard += 1
    }
    return out
  }

  function merge(incoming: OrgTreeNode[]): void {
    if (!incoming.length) return
    const map = new Map(nodes.value.map((n) => [n.org_unit_id, n]))
    for (const n of incoming) map.set(n.org_unit_id, n)
    nodes.value = [...map.values()]
  }

  /** 载入根节点（depth 1）。时点切换、视图切换都会走这里 */
  async function load(nextView?: ViewCode | null, force = false): Promise<void> {
    // 只接受该租户真实存在的视图；外部传了不存在的编码时退回动态默认值
    if (
      nextView &&
      nextView !== viewCode.value &&
      availableViews.value.some((v) => v.value === nextView)
    ) {
      viewCode.value = nextView
      force = true
    }
    if (!viewCode.value) {
      const ok = await ensureView()
      if (!ok) {
        // 没有可用视图：明确空状态，不请求 org-tree（否则后端 400，页面报网络异常）
        nodes.value = []
        policyVersion.value = 0
        error.value = null
        version.value += 1
        return
      }
    }
    const currentView = viewCode.value
    if (!currentView) return

    if (inflight) return inflight
    if (!force && tm.loading) return

    inflight = (async () => {
      // 时点统一从 utils/timeParams 取（snake_case，committed 值）。
      // 这里不再读 ctx.as_of：只留一个来源，防止 store 与页面各拼一套。
      const data = await tm.load((_ctx, signal) =>
        getOrgTree(
          {
            view_code: currentView,
            depth: 1,
            ...currentTimeParams()
          },
          signal
        )
      )
      if (!data) {
        error.value = tm.error?.message ?? null
        return
      }
      // 整树重载：先清空，避免上一个时点的子节点残留
      nodes.value = [...data.nodes]
      policyVersion.value = data.policy_version
      error.value = null
      version.value += 1
    })()

    try {
      await inflight
    } finally {
      inflight = null
    }
  }

  /**
   * 懒加载某节点的直接子级。
   * 用独立 AbortController：不占用 timeMachine 的单通道，否则展开子节点会把主树请求取消。
   */
  async function loadChildren(parentId: string): Promise<void> {
    const currentView = viewCode.value
    if (!currentView) return
    const parent = findNode(parentId)
    if (!parent?.has_children) return
    if (childrenOf(parentId).length > 0) return
    if (loadingChildren.value.has(parentId)) return

    loadingChildren.value = new Set(loadingChildren.value).add(parentId)
    childCtrl?.abort()
    const ctrl = new AbortController()
    childCtrl = ctrl
    try {
      const data = await getOrgTree(
        {
          view_code: currentView,
          parent_id: parentId,
          depth: 1,
          ...currentTimeParams()
        },
        ctrl.signal
      )
      merge(data.nodes)
      version.value += 1
    } catch (e) {
      if ((e as { code?: string }).code !== 'ABORTED') {
        error.value = (e as Error).message
      }
    } finally {
      const next = new Set(loadingChildren.value)
      next.delete(parentId)
      loadingChildren.value = next
    }
  }

  /**
   * 关键字筛选：只请求“命中节点 + 完整祖先链”，并合并进当前索引。
   *
   * <p>不替换 nodes：用户清空搜索后仍保留已展开的树；搜索结果里的祖先会被补进来，
   * 因此前端按 parent_id 摊平时能画出完整路径，而不是孤零零一条命中行。</p>
   */
  async function search(keyword: string): Promise<void> {
    const kw = keyword.trim()
    if (!kw) return
    if (!viewCode.value) {
      const ok = await ensureView()
      if (!ok) return
    }
    const currentView = viewCode.value
    if (!currentView) return

    searchCtrl?.abort()
    const ctrl = new AbortController()
    searchCtrl = ctrl
    const seq = ++searchSeq
    searching.value = true
    try {
      const data = await getOrgTree(
        {
          view_code: currentView,
          keyword: kw,
          ...currentTimeParams()
        },
        ctrl.signal
      )
      if (seq !== searchSeq) return
      merge(data.nodes)
      version.value += 1
    } catch (e) {
      if ((e as { code?: string }).code !== 'ABORTED' && seq === searchSeq) {
        error.value = (e as Error).message
      }
    } finally {
      if (seq === searchSeq) searching.value = false
    }
  }

  return {
    viewCode,
    viewsReady,
    viewsError,
    views,
    availableViews,
    hasViews,
    ensureView,
    reloadViews,
    nodes,
    roots,
    total,
    policyVersion,
    error,
    version,
    loadingChildren,
    searching,
    load,
    loadChildren,
    search,
    childrenOf,
    findNode,
    breadcrumb
  }
})
