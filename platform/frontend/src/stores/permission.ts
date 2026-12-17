/**
 * UI 权限闸门 Store
 *
 * 唯一来源：`/auth/me` 的 `permissions`（契约 §1）。
 *
 * 为什么不再打 `/check`：
 *  - 契约 §7 说明 `/check` 是外部契约、非前端使用；
 *  - 列表页逐行判断若都走 /check，一个页面就是几十次 RTT；
 *  - 两套权限判断会让"页面能点"和"接口放行"出现两套事实。
 *
 * 原则：fail-closed —— 没加载到 / 加载失败 一律视为无权限。
 * 提醒：这里只是**显示层**，真正的边界永远在后端。
 */
import { computed } from 'vue'
import { defineStore } from 'pinia'
import { useAuthStore } from './auth'

export const usePermissionStore = defineStore('permission', () => {
  const auth = useAuthStore()

  const loading = computed(() => auth.loading)
  const error = computed(() => auth.error)

  /** 无权限时返回 false */
  function can(code?: string): boolean {
    return auth.can(code)
  }

  /**
   * 兼容旧调用点：确保权限已加载。
   * permissions 不随 as_of 变化（契约 §1 不区分时点），因此不需要按时间轴清缓存。
   */
  async function ensure(_codes: string[] = []): Promise<void> {
    if (!auth.me && auth.tokenPresent) await auth.fetchMe()
  }

  return { loading, error, can, ensure }
})
