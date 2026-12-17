/**
 * 示例扩展（v1.5 P3 验收用）
 *
 * 演示四个白名单插槽都在工作：
 *  - nav.items      → 顶部导航「扩展入口」
 *  - list.actions   → 角色列表页操作区「导出角色清单」
 *  - detail.tabs    → 角色详情页「示例扩展页签」
 *  - field.renderer → 角色列表 scope_type 列的扩展徽标
 *
 * 删掉 `src/extensions/demo/` 目录后重新 `npm run build`，
 * 注册表的 glob 匹配为空，以上四处全部消失，产物行为回到原样。
 */
import type { ExtensionDefinition } from '../types'
import DemoNavItem from './DemoNavItem.vue'
import DemoRoleExportButton from './DemoRoleExportButton.vue'
import DemoRoleExtensionTab from './DemoRoleExtensionTab.vue'
import DemoScopeBadge from './DemoScopeBadge.vue'

const demoExtension: ExtensionDefinition = {
  id: 'demo',
  'nav.items': [DemoNavItem],
  'list.actions': [{ page: 'role', component: DemoRoleExportButton }],
  'detail.tabs': [
    {
      page: 'role',
      id: 'demo-extension',
      label: '示例扩展',
      component: DemoRoleExtensionTab,
      order: 90
    }
  ],
  'field.renderer': [{ page: 'role', field: 'scope_type', component: DemoScopeBadge }]
}

export default demoExtension
