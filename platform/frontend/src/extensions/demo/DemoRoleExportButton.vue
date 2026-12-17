<script setup lang="ts">
/**
 * 示例扩展：列表操作区按钮（插槽 list.actions）
 *
 * 只使用平台通过 slotProps 显式传入的数据（roles / roleCode），
 * 不访问全局 store、不改页面结构。这就是扩展的边界。
 */
import { computed } from 'vue'
import { ElMessage } from 'element-plus'
import type { RoleSummary } from '@/types'

const props = defineProps<{
  roles?: RoleSummary[]
  roleCode?: string
}>()

const roleCount = computed(() => props.roles?.length ?? 0)

function exportRoles(): void {
  const roles = props.roles ?? []
  if (roles.length === 0) {
    ElMessage.warning('当前没有可导出的角色')
    return
  }
  // 示例只做前端提示，不调用任何写接口
  ElMessage.success(`扩展按钮生效：当前共 ${roles.length} 个角色，选中 ${props.roleCode || '无'}`)
}
</script>

<template>
  <el-button size="small" data-extension="demo-role-export" @click="exportRoles">
    导出角色清单（扩展 {{ roleCount }}）
  </el-button>
</template>
