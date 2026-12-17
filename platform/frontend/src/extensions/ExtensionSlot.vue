<script setup lang="ts">
/**
 * 命名插槽渲染器（v1.5 P3）
 *
 * 平台只在固定位置放这个组件；扩展只能往 `nav.items` / `list.actions` 注入。
 * `detail.tabs` 与 `field.renderer` 需要平台参与结构（页签按钮/单元格），
 * 由页面直接调用 registry 的查询函数，见 RoleView。
 *
 * slotProps 原样透传给扩展组件：扩展拿到的是平台显式给的数据，
 * 不能自行访问路由或 store 之外的内部状态。
 */
import { computed } from 'vue'
import { listActionComponents, navItemComponents } from './registry'
import type { SlotName } from './types'

const props = defineProps<{
  name: Extract<SlotName, 'nav.items' | 'list.actions'>
  page?: string
  slotProps?: Record<string, unknown>
}>()

const components = computed(() =>
  props.name === 'nav.items'
    ? navItemComponents()
    : listActionComponents(props.page ?? '')
)
</script>

<template>
  <component
    :is="component"
    v-for="(component, index) in components"
    :key="index"
    v-bind="slotProps ?? {}"
  />
</template>
