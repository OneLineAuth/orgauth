/**
 * 管理员「切换查看身份」（Act as）
 *
 * 职责：选择器数据、切换/退出动作、前端会话保存。
 * - 当前代看目标只存 sessionStorage（`utils/token` 的 `orgauth.act_as_party_id`）：
 *   刷新页面保持，关闭浏览器失效；**不写 cookie / localStorage**。
 * - 不在这里做权限判断：入口是否显示由 `enabled` + 管理员角色决定，
 *   目标是否可选、切换是否允许一律由后端校验。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import type { ActAsCandidate } from '@/types'
import { enterActAs, exitActAs, getActAsCandidates } from '@/api/auth'
import {
  clearActAsPartyId,
  getActAsPartyId,
  setActAsPartyId
} from '@/utils/token'
import { useAuthStore } from './auth'
import { useOrgTreeStore } from './orgTree'

export const useActAsStore = defineStore('actAs', () => {
  const auth = useAuthStore()

  const enabled = ref(false)
  const candidates = ref<ActAsCandidate[]>([])
  const loading = ref(false)
  const loaded = ref(false)
  const switching = ref(false)
  const error = ref('')
  /** 本会话是否已弹过「代看态仅可查看业务只读视图」提示；退出代看时复位。 */
  const redirectToastShown = ref(false)
  /** 前端会话里的目标 party；刷新后从 sessionStorage 恢复。 */
  const partyId = ref(getActAsPartyId())

  const info = computed(() => auth.me?.act_as ?? null)
  const isActing = computed(() => Boolean(info.value))
  const currentName = computed(
    () => info.value?.party_name || auth.me?.party_name || info.value?.party_id || ''
  )
  const currentRoleNames = computed(() => auth.roles.map((r) => r.role_name).filter(Boolean))

  /** 进入时加载一次；`force` 用于开关变化后重新确认。 */
  async function loadCandidates(force = false): Promise<void> {
    if (loading.value) return
    if (loaded.value && !force) return
    loading.value = true
    error.value = ''
    try {
      const res = await getActAsCandidates()
      enabled.value = Boolean(res.enabled)
      candidates.value = res.candidates ?? []
      loaded.value = true
      // 开关关闭时后端会忽略 X-Act-As，前端也必须丢掉遗留会话。
      if (!enabled.value && partyId.value) {
        clearActAsPartyId()
        partyId.value = ''
      }
    } catch (e) {
      error.value = (e as Error).message
    } finally {
      loading.value = false
    }
  }

  async function switchTo(target: string): Promise<void> {
    if (!target || switching.value) return
    switching.value = true
    error.value = ''
    try {
      const res = await enterActAs(target)
      setActAsPartyId(res.party_id)
      partyId.value = res.party_id
      const ok = await auth.fetchMe()
      if (!ok) {
        // 切换接口成功但 /auth/me 失败：不要留下"看起来在代看"的前端状态。
        clearActAsPartyId()
        partyId.value = ''
        throw new Error('切换后获取身份失败，请重试')
      }
      await useOrgTreeStore().reloadViews()
    } catch (e) {
      error.value = (e as Error).message
      throw e
    } finally {
      switching.value = false
    }
  }

  async function backToAdmin(): Promise<void> {
    if (switching.value) return
    switching.value = true
    error.value = ''
    const from = partyId.value || info.value?.party_id || ''
    try {
      await exitActAs(from)
      clearActAsPartyId()
      partyId.value = ''
      redirectToastShown.value = false
      const ok = await auth.fetchMe()
      if (!ok) throw new Error('回到管理员失败，请刷新页面')
      await useOrgTreeStore().reloadViews()
    } catch (e) {
      error.value = (e as Error).message
      throw e
    } finally {
      switching.value = false
    }
  }

  /** 登出时清掉代看会话，避免下一个登录者继承。 */
  function reset(): void {
    clearActAsPartyId()
    partyId.value = ''
    candidates.value = []
    loaded.value = false
    enabled.value = false
    error.value = ''
    redirectToastShown.value = false
  }

  return {
    enabled,
    candidates,
    loading,
    loaded,
    switching,
    error,
    redirectToastShown,
    partyId,
    info,
    isActing,
    currentName,
    currentRoleNames,
    loadCandidates,
    switchTo,
    backToAdmin,
    reset
  }
})
