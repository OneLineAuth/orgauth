<script setup lang="ts">
/**
 * 概念悬浮提示：术语旁的问号。
 *
 * 一个定义 + 一个例子；定义里不写实现细节，例子用平台全貌文档里的场景。
 * 内容用内联样式，避免 Teleport 到 body 后 scoped 样式失效。
 */
defineProps<{
  term: string
  definition: string
  example?: string
}>()
</script>

<template>
  <el-tooltip placement="top" effect="light" :show-after="120">
    <template #content>
      <div style="max-width: 300px; line-height: 1.6">
        <div style="font-weight: 600; margin-bottom: 4px">{{ term }}</div>
        <div style="font-size: 12px; color: #374151">{{ definition }}</div>
        <div v-if="example" style="margin-top: 6px; font-size: 12px; color: #6b7280">
          例：{{ example }}
        </div>
      </div>
    </template>
    <span
      class="term-tip__trigger"
      tabindex="0"
      role="button"
      :aria-label="`${term}：${definition}`"
    >?</span>
  </el-tooltip>
</template>

<style scoped lang="scss">
.term-tip__trigger {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 14px;
  height: 14px;
  margin-left: 4px;
  border: 1px solid #cbd5e1;
  border-radius: 50%;
  background: #fff;
  color: #6b7280;
  font-size: 10px;
  line-height: 1;
  vertical-align: middle;
  cursor: help;

  &:hover,
  &:focus {
    border-color: #1d4ed8;
    color: #1d4ed8;
    outline: none;
  }
}
</style>
