<script setup lang="ts">
/**
 * 应用外壳
 *
 * 公开页（登录 / 回调 / 403）只渲染 RouterView，不显示导航与时间轴——
 * 未登录时时间轴没有意义，且避免"未登录也能拖时间轴"的误解。
 *
 * #orgauth-banner-host 必须排在 <header> 之前：TimeMachine 用 Teleport 把
 * 历史只读警告条挂到这里，Teleport 挂载时宿主必须已在 DOM 中。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import TimeMachine from '@/components/TimeMachine/index.vue'
import ActAsSwitcher from '@/components/ActAsSwitcher.vue'
import OnboardingGuide from '@/components/Guidance/OnboardingGuide.vue'
import { isOnboardingCompleted } from '@/components/Guidance/onboarding'
import { navItems } from '@/router'
import { getOrgTree } from '@/api'
import { useTimeMachineStore } from '@/stores/timeMachine'
import { useAuthStore } from '@/stores/auth'
import { useActAsStore } from '@/stores/actAs'
import { useOrgTreeStore } from '@/stores/orgTree'
import { useBrandingStore } from '@/stores/branding'
import { useUiConfigStore } from '@/stores/uiConfig'
import { ExtensionSlot } from '@/extensions'
import { currentTimeParams } from '@/utils/timeParams'

const tm = useTimeMachineStore()
const auth = useAuthStore()
const actAs = useActAsStore()
const orgStore = useOrgTreeStore()
const branding = useBrandingStore()
const uiConfig = useUiConfigStore()
const route = useRoute()
const router = useRouter()
const guideRef = ref<{ open: () => void } | null>(null)
const switcherOpen = ref(false)
const actingDeptName = ref('')
/** 自动弹一次即可：跳过/去这里都会写完成标记，不再由路由变化重复触发 */
let autoGuideChecked = false

const isPublic = computed(() => Boolean(route.meta.public))
const isWorkspace = computed(() => route.meta.workspace === true)
const isAdmin = computed(
  () => auth.can('role:update') || auth.can('org:update') || auth.can('change:execute')
)
/** 代看入口的显示条件：有权限 + 后端开关开启 + 当前不在代看中 */
const canSwitchIdentity = computed(
  () => isAdmin.value && actAs.enabled && !actAs.isActing
)
const actingRoleText = computed(() => actAs.currentRoleNames.join('、'))
const actingIdentityText = computed(() => {
  if (!actAs.isActing) return ''
  const dept = actingDeptName.value || '未分配主部门'
  const role = actingRoleText.value
  return role ? `${actAs.currentName}（${dept} · ${role}）` : `${actAs.currentName}（${dept}）`
})
const visibleNav = computed(() =>
  navItems.filter(
    (n) =>
      (!n.permission || auth.can(n.permission)) &&
      // B-11：未配置/已关闭的功能不进导航（默认关闭批量导入入口）
      (!n.feature || uiConfig.featureEnabled(n.feature))
  )
)

/** 页头品牌文案由白标驱动；业务只读视图沿用旧文案的拼接方式 */
const brandText = computed(() =>
  isWorkspace.value ? `${branding.productName} · 业务只读视图` : branding.productName
)

/** 无分组的页面直接平铺；有 navGroup 的收进「系统管理」等下拉，避免导航继续变长 */
type NavItem = (typeof navItems)[number]

const topNav = computed(() => visibleNav.value.filter((n) => !n.navGroup))

const navGroups = computed(() => {
  const groups: { name: string; items: NavItem[] }[] = []
  for (const item of visibleNav.value) {
    const groupName = item.navGroup
    if (!groupName) continue
    let group = groups.find((g) => g.name === groupName)
    if (!group) {
      group = { name: groupName, items: [] }
      groups.push(group)
    }
    group.items.push(item)
  }
  return groups
})

/** 当前路由落在某个分组里时，分组入口同样高亮 */
const activeGroup = computed(
  () => navGroups.value.find((g) => g.items.some((i) => i.path === route.path))?.name ?? ''
)

function onLogout(): void {
  actAs.reset()
  const url = auth.logout()
  if (url) window.location.assign(url)
  else void router.replace({ name: 'login' })
}

/** 代看头部展示：主部门名称用组织树映射，取不到时退回组织 ID，不阻断切换。 */
async function resolveActingDept(): Promise<void> {
  const orgId = actAs.info?.primary_org_unit_id
  if (!orgId) {
    actingDeptName.value = ''
    return
  }
  actingDeptName.value = orgId
  try {
    const hasView = await orgStore.ensureView()
    const viewCode = orgStore.viewCode
    if (!hasView || !viewCode) return
    const data = await getOrgTree({ view_code: viewCode, depth: 3, ...currentTimeParams() })
    actingDeptName.value =
      data.nodes.find((n) => n.org_unit_id === orgId)?.org_name || orgId
  } catch {
    /* 名称仅用于展示 */
  }
}

async function onBackToAdmin(): Promise<void> {
  try {
    await actAs.backToAdmin()
    ElMessage.success('已回到管理员身份')
    window.setTimeout(() => window.location.reload(), 250)
  } catch (e) {
    ElMessage.error((e as Error).message || '回到管理员失败')
  }
}

watch(
  () => [actAs.isActing, actAs.info?.primary_org_unit_id] as const,
  () => {
    if (actAs.isActing) void resolveActingDept()
    else actingDeptName.value = ''
  },
  { immediate: true }
)

function openGuide(): void {
  guideRef.value?.open()
}

/** 文档站是独立静态站（nginx /docs/），不走前端路由，直接新窗口打开。 */
function openDocs(): void {
  window.open('/docs/', '_blank', 'noopener')
}

/** 外链（开源仓库等）统一新窗口打开 */
function openExternal(url: string): void {
  window.open(url, '_blank', 'noopener')
}

/**
 * 首次登录自动弹引导：
 * 只在已登录、非公开页、非业务只读视图、且当前账号能看到管理导航时触发。
 * 每次应用启动最多检查一次，避免用户关闭后又被路由变化弹回来。
 */
function maybeAutoShowGuide(): void {
  if (autoGuideChecked) return
  if (!auth.isAuthenticated) return
  if (route.meta.public || route.meta.workspace) return
  if (!isAdmin.value) return
  autoGuideChecked = true
  if (isOnboardingCompleted()) return
  window.setTimeout(() => {
    if (!isOnboardingCompleted()) guideRef.value?.open()
  }, 500)
}

onMounted(() => {
  maybeAutoShowGuide()
})

// auth.me 是异步加载的：挂载瞬间 isAdmin 还是 false，不能只判一次。
// isAdmin 变为 true（me 到达）后再加载候选人；immediate 覆盖"挂载即已登录"。
watch(
  isAdmin,
  (v) => { if (v) void actAs.loadCandidates() },
  { immediate: true }
)
watch(() => [auth.isAuthenticated, route.fullPath] as const, maybeAutoShowGuide)
</script>

<template>
  <!-- 公开页：极简布局 -->
  <RouterView v-if="isPublic" />

  <!-- 业务页：完整外壳 -->
  <div v-else class="app" :class="{ 'app--readonly': tm.readOnly }">
    <!--
      历史/未来只读横幅：外壳自己渲染，不再由 TimeMachine Teleport 过来。
      2026-11-19：横幅必须让"时点已生效"这件事**一眼可见** —— 明确写出
      「当前为历史时点：YYYY-MM-DD（as_of）」以及可选的认知时点，
      否则用户选完时间后无法判断到底生效了没有。
    -->
    <div v-show="tm.readOnly" class="app__banner" role="alert">
      <span class="app__banner-icon">⚠</span>
      <span class="app__banner-text">
        <b v-if="tm.isHistory">当前为历史时点：{{ tm.committedAsOf }}（as_of）</b>
        <b v-else>当前为未来时点：{{ tm.committedAsOf }}（as_of）</b>
        <span class="app__banner-sub">
          页面展示该时点生效的事实 · {{ tm.asKnownAt !== tm.today ? `认知时点 ${tm.asKnownAt}（as_known_at，当时记录） · ` : '' }}只读，不能修改
        </span>
      </span>
      <span class="app__banner-spacer" />
      <button class="app__banner-btn" type="button" @click="tm.resetToToday()">回到今天</button>
    </div>

    <header class="app__header">
      <div class="app__brand">
        <img
          v-if="branding.hasLogo"
          class="app__logo"
          :src="branding.branding.logo_url"
          :alt="branding.productName"
        />
        <template v-else>{{ brandText }}</template>
        <span v-if="!isWorkspace && branding.isDefaultProduct">OrgAuth 管理控制台</span>
      </div>

      <nav v-if="isAdmin && !isWorkspace" class="app__nav">
        <RouterLink
          v-for="n in topNav"
          :key="n.path"
          :to="n.path"
          class="app__nav-item"
          active-class="is-active"
        >
          {{ n.label }}
        </RouterLink>

        <el-dropdown
          v-for="g in navGroups"
          :key="g.name"
          trigger="click"
          class="app__nav-group"
          :class="{ 'is-active': activeGroup === g.name }"
        >
          <button
            type="button"
            class="app__nav-item app__nav-group-trigger"
            :class="{ 'is-active': activeGroup === g.name }"
          >
            {{ g.name }}<span class="app__nav-caret">▾</span>
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item
                v-for="n in g.items"
                :key="n.path"
                @click="router.push(n.path)"
              >
                {{ n.label }}
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>

        <!-- v1.5 P3 命名插槽：nav.items（扩展只能往这里加导航项，不能改路由） -->
        <ExtensionSlot name="nav.items" />
      </nav>

      <span class="app__spacer" />


      <!-- 开源：GitHub / Gitee 两个仓库入口，新窗口打开 -->
      <el-dropdown v-if="isAdmin && !isWorkspace" trigger="click" class="app__help">
        <button type="button" class="app__help-btn">
          开源<span class="app__nav-caret">▾</span>
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item @click="openExternal('https://github.com/OneLineAuth/orgauth')">GitHub 仓库</el-dropdown-item>
            <el-dropdown-item @click="openExternal('https://gitee.com/gahaya/orgauth')">Gitee 仓库</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>

      <!-- 帮助菜单：首次引导可重看，入口固定在页头 -->
      <el-dropdown v-if="isAdmin && !isWorkspace" trigger="click" class="app__help">
        <button type="button" class="app__help-btn">
          帮助<span class="app__nav-caret">▾</span>
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item @click="openGuide">重新查看操作指引</el-dropdown-item>
            <el-dropdown-item @click="openDocs">打开文档站</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>

      <TimeMachine v-if="isAdmin && !isWorkspace" />

      <div class="app__user">
        <RouterLink v-if="isAdmin && !isWorkspace" to="/workspace" class="app__user-link">业务只读视图</RouterLink>

        <template v-if="actAs.isActing">
          <span class="app__acting" :title="actingIdentityText">
            当前身份：{{ actingIdentityText }}
          </span>
          <el-button
            size="small"
            type="primary"
            plain
            :loading="actAs.switching"
            @click="onBackToAdmin"
          >
            回到管理员
          </el-button>
        </template>

        <template v-else>
          <span class="app__user-name">{{ auth.displayName || '未登录' }}</span>
          <el-button
            v-if="canSwitchIdentity && !isWorkspace"
            size="small"
            text
            type="primary"
            @click="switcherOpen = true"
          >
            切换查看身份
          </el-button>
        </template>

        <span class="app__user-tenant">{{ auth.me?.tenant_id }}</span>
        <el-button size="small" text @click="onLogout">退出</el-button>
      </div>
    </header>

    <main class="app__main">
      <RouterView v-slot="{ Component }">
        <component :is="Component" />
      </RouterView>
    </main>

    <ActAsSwitcher v-model="switcherOpen" />
    <OnboardingGuide ref="guideRef" />
  </div>
</template>

<style scoped lang="scss">
.app {
  display: flex;
  flex-direction: column;
  height: 100vh;
  overflow: hidden;
  background: #f6f7f9;
}

/* 历史/未来只读横幅（原先由 TimeMachine Teleport 过来，现由外壳直接渲染） */
.app__banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 16px;
  background: repeating-linear-gradient(135deg, #fef3c7, #fef3c7 12px, #fde68a 12px, #fde68a 24px);
  border-bottom: 1px solid #f59e0b;
  color: #78350f;
  font-size: 13px;
}

.app__banner-icon {
  font-size: 14px;
}

/* 主句（时点）加粗，副句说明只读与认知时点：两者必须能分开读 */
.app__banner-text {
  display: flex;
  flex-direction: column;
  gap: 1px;
  line-height: 1.35;
}

.app__banner-text b {
  font-size: 13px;
  letter-spacing: 0.2px;
}

.app__banner-sub {
  font-size: 12px;
  color: #92400e;
  opacity: 0.9;
}

.app__banner-spacer {
  flex: 1;
}

.app__banner-btn {
  padding: 2px 10px;
  font-size: 12px;
  background: #fff;
  border: 1px solid #d97706;
  color: #92400e;
  border-radius: 4px;
  cursor: pointer;
}

.app__header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px 16px;
  background: #fff;
  border-bottom: 1px solid #e5e7eb;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.04);
  z-index: 10;
  min-height: 52px;
}

.app__brand {
  font-size: 17px;
  font-weight: 700;
  /* v1.5 P2：主色由 branding 写入 --orgauth-color-primary；回退值=改造前的主色 */
  color: var(--orgauth-color-primary, #1d4ed8);
  letter-spacing: 0.5px;
  white-space: nowrap;
  display: inline-flex;
  align-items: center;
  gap: 6px;

  span {
    margin-left: 6px;
    font-size: 10px;
    font-weight: 400;
    color: var(--orgauth-color-primary, #1e40af);
    background: var(--orgauth-color-primary-bg, #dbeafe);
    padding: 2px 6px;
    border-radius: 4px;
    letter-spacing: 0;
  }
}

/* 白标 Logo：只约束高度，避免把页头撑高 */
.app__logo {
  height: 26px;
  max-width: 180px;
  object-fit: contain;
}

/* 导航条：浅色容器 + 下划线式选中，比原来一块块填充更干净 */
.app__nav {
  display: flex;
  align-items: center;
  gap: 1px;
  margin-left: 6px;
  padding: 2px;
  background: #f8fafc;
  border: 1px solid #eef0f3;
  border-radius: 8px;
  flex: 1 1 auto;
  min-width: 0;
  overflow-x: auto;
  scrollbar-width: none;

  &::-webkit-scrollbar {
    display: none;
  }
}

.app__nav-item {
  flex: 0 0 auto;
  position: relative;
  padding: 5px 8px;
  font-size: 12.5px;
  color: #4b5563;
  border-radius: 6px;
  text-decoration: none;
  white-space: nowrap;
  transition: background 0.15s, color 0.15s;

  &:hover {
    background: #f1f5f9;
    color: #1f2937;
  }

  &.is-active {
    background: #fff;
    color: var(--orgauth-color-primary, #1d4ed8);
    font-weight: 600;
    box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
  }
}

.app__nav-group {
  flex: 0 0 auto;
}

/* 分组入口沿用 .app__nav-item 的视觉，只去掉原生 button 外观 */
.app__nav-group-trigger {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  border: none;
  background: transparent;
  font-family: inherit;
  cursor: pointer;
}

.app__nav-group.is-active .app__nav-group-trigger,
.app__nav-group-trigger.is-active {
  background: #fff;
  color: var(--orgauth-color-primary, #1d4ed8);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}

.app__nav-caret {
  font-size: 9px;
  color: #9ca3af;
}

.app__nav-group.is-active .app__nav-caret,
.app__nav-group-trigger.is-active .app__nav-caret {
  color: var(--orgauth-color-primary, #1d4ed8);
}

.app__spacer {
  flex: 0 0 8px;
}

.app__help {
  flex: none;
}

.app__help-btn {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 5px 8px;
  border: 1px solid #eef0f3;
  border-radius: 6px;
  background: #f8fafc;
  color: #4b5563;
  font-size: 12.5px;
  font-family: inherit;
  white-space: nowrap;
  cursor: pointer;

  &:hover {
    background: #f1f5f9;
    color: #1f2937;
  }
}

.app__header :deep(.tm) {
  flex: none;
}

.app__user {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
  white-space: nowrap;
  padding-left: 12px;
  border-left: 1px solid #eef0f3;
  font-size: 13px;
}

.app__user-name {
  color: #374151;
}

/* 代看中的身份徽标：明显区别于普通用户名，提醒当前不是管理员本人 */
.app__acting {
  max-width: 320px;
  overflow: hidden;
  text-overflow: ellipsis;
  padding: 3px 9px;
  border: 1px solid #fcd34d;
  border-radius: 999px;
  background: #fffbeb;
  color: #92400e;
  font-size: 12px;
  font-weight: 600;
}

.app__user-link {
  font-size: 12px;
  color: var(--orgauth-color-primary, #1d4ed8);
  text-decoration: none;
  padding: 3px 8px;
  border-radius: 4px;

  &:hover {
    background: var(--orgauth-color-primary-bg, #eff6ff);
  }
}

.app__user-tenant {
  font-size: 11px;
  color: #9ca3af;
}

.app__main {
  flex: 1;
  min-height: 0;
  display: flex;
  overflow: hidden;
}

.app--readonly .app__main {
  filter: saturate(0.92);
}
</style>
