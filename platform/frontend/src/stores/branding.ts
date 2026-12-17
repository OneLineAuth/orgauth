/**
 * 白标 Store（v1.5 P2）
 *
 * 启动时（App 挂载之前，见 main.ts）拉一次 `/api/v1/system/branding` 并写入这里。
 * 所有视觉落点都只读这个 store：标题、页头 Logo、主色、登录页文案、页脚。
 *
 * 失败/未配置时回落 DEFAULT_BRANDING —— 界面与改造前完全一致，不出现空白。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { getBranding } from '@/api/system'
import { DEFAULT_BRANDING, type Branding } from '@/types'
import { applyFavicon, applyTheme, isDefaultProductName, mergeBranding } from '@/utils/branding'

export const useBrandingStore = defineStore('branding', () => {
  const branding = ref<Branding>({ ...DEFAULT_BRANDING })
  const loaded = ref(false)
  const error = ref('')

  const productName = computed(() => branding.value.product_name)
  const themePrimary = computed(() => branding.value.theme_primary)
  const isDefaultProduct = computed(() => isDefaultProductName(branding.value.product_name))
  const hasLogo = computed(() => branding.value.logo_url !== '')
  /** 演示环境提示：文案完全来自配置，空串=不显示（生产默认） */
  const demoNotice = computed(() => branding.value.demo_notice)

  /** 把当前 branding 落到 DOM（CSS 变量 / favicon）。重复调用是幂等的。 */
  function apply(): void {
    applyTheme(branding.value.theme_primary)
    applyFavicon(branding.value.favicon_url)
  }

  /**
   * @param force true 时忽略"已加载"标记重新拉取（运维改配置重启后刷新页面仍会重新拉，
   *              这里主要给测试/手工刷新用）
   */
  async function load(force = false): Promise<void> {
    if (loaded.value && !force) return
    try {
      const remote = await getBranding()
      branding.value = mergeBranding(remote)
      error.value = ''
    } catch (e) {
      // 后端不可用不能挡住登录页：缺省值就是出厂外观
      branding.value = { ...DEFAULT_BRANDING }
      error.value = (e as Error).message || '白标配置加载失败'
    } finally {
      loaded.value = true
      apply()
    }
  }

  return {
    branding,
    loaded,
    error,
    productName,
    themePrimary,
    isDefaultProduct,
    hasLogo,
    demoNotice,
    apply,
    load
  }
})
