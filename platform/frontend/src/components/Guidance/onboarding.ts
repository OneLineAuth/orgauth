/**
 * 首次使用引导的本地状态。
 *
 * 统一前缀 orgauth.onboarding.*；只存“是否完成”，不记录个人或租户数据。
 * localStorage 不可用时按“已完成”处理，避免每次进入都弹。
 */
const COMPLETED_KEY = 'orgauth.onboarding.completed'

export function isOnboardingCompleted(): boolean {
  try {
    return window.localStorage.getItem(COMPLETED_KEY) === '1'
  } catch {
    return true
  }
}

export function markOnboardingCompleted(): void {
  try {
    window.localStorage.setItem(COMPLETED_KEY, '1')
  } catch {
    /* 隐私模式等场景忽略：本次跳过即可，不阻塞使用 */
  }
}
