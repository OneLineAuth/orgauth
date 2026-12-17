<script setup lang="ts">
/**
 * 列表分页条（全站统一）
 *
 * 设计约束（2026-11-18 调整）：
 * - **始终渲染**：total ≤ size 时也显示总数、每页条数选择器和页码，
 *   单页时上一页/下一页由 Element Plus 自动禁用。之前"少于等于一页就不渲染"
 *   会让用户以为列表不能分页，也不知道一共有多少条。
 * - 每页条数固定提供 10 / 20 / 50 三档；改条数只发 `update:size`，
 *   由页面决定是否回到第 1 页（服务端分页需要重新请求，本地分页只需改切片）。
 * - 只受控：页码由页面持有，本组件不保存副本，避免"组件内页码"和请求页码漂移。
 */
withDefaults(
  defineProps<{
    total: number
    page: number
    size?: number
  }>(),
  { size: 20 }
)

const emit = defineEmits<{
  (e: 'update:page', page: number): void
  (e: 'update:size', size: number): void
}>()

const PAGE_SIZES = [10, 20, 50]

function onChange(page: number): void {
  emit('update:page', page)
}

function onSizeChange(size: number): void {
  emit('update:size', size)
}
</script>

<template>
  <div class="orgauth-pager" data-testid="pager-bar">
    <el-pagination
      background
      layout="total, sizes, prev, pager, next, jumper"
      :total="total"
      :page-size="size"
      :page-sizes="PAGE_SIZES"
      :current-page="page"
      :hide-on-single-page="false"
      @current-change="onChange"
      @size-change="onSizeChange"
    />
  </div>
</template>

<style scoped lang="scss">
.orgauth-pager {
  display: flex;
  justify-content: flex-end;
  padding-top: 12px;
  min-height: 32px;
}
</style>
