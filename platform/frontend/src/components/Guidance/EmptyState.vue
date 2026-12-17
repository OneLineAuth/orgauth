<script setup lang="ts">
/**
 * 空状态引导：列表为空时，不只说“暂无数据”。
 *
 * 固定两行：为什么可能为空（reason）+ 下一步做什么（next）；操作按钮通过默认插槽传入。
 */
withDefaults(
  defineProps<{
    title: string
    reason?: string
    next?: string
    compact?: boolean
  }>(),
  { reason: '', next: '', compact: false }
)
</script>

<template>
  <div class="state-block state-block--empty" :class="{ 'empty-guide--compact': compact }">
    <div class="state-block__title">{{ title }}</div>
    <div v-if="reason" class="state-block__desc">
      <span class="empty-guide__label">为什么可能为空：</span>{{ reason }}
    </div>
    <div v-if="next" class="state-block__desc">
      <span class="empty-guide__label">下一步：</span>{{ next }}
    </div>
    <slot />
  </div>
</template>

<style scoped lang="scss">
.empty-guide--compact {
  padding: 18px 12px;
  gap: 4px;
}

.empty-guide__label {
  color: #6b7280;
  font-weight: 500;
}
</style>
