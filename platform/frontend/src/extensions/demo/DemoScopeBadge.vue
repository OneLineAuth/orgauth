<script setup lang="ts">
/**
 * 示例扩展：字段渲染器（插槽 field.renderer）
 *
 * 命中 `page=role` + `field=scope_type` 时替换平台默认单元格；
 * 未命中时平台继续用默认渲染，扩展不影响其它字段。
 */
import { computed } from 'vue'
import type { RoleSummary } from '@/types'

const props = defineProps<{
  value?: string
  row?: RoleSummary
}>()

const label = computed(() => props.value || '—')
</script>

<template>
  <span class="demo-scope" data-extension="demo-field-renderer">
    {{ label }}<em>扩展</em>
  </span>
</template>

<style scoped>
.demo-scope {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  color: #0f766e;
  background: #f0fdfa;
  border: 1px solid #99f6e4;
  border-radius: 4px;
  padding: 1px 6px;
}
.demo-scope em {
  font-style: normal;
  font-size: 10px;
  color: #0d9488;
  border-left: 1px solid #99f6e4;
  padding-left: 4px;
}
</style>
