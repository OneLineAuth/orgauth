<script setup lang="ts">
/**
 * 示例扩展：详情页签内容（插槽 detail.tabs）
 *
 * 平台负责渲染页签按钮；扩展只提供标题（在 index.ts 里）与这个内容组件。
 * 页签出现的位置与其它页签一致，扩展不能改页签排序之外的任何结构。
 */
defineProps<{
  roleCode?: string
}>()
</script>

<template>
  <div class="demo-tab" data-extension="demo-role-tab">
    <div class="demo-tab__title">示例扩展页签</div>
    <p class="demo-tab__text">
      这是 <code>src/extensions/demo/</code> 通过 <code>detail.tabs</code> 插槽注入的内容。
      当前角色：<b>{{ roleCode || '未选择' }}</b>。
    </p>
    <p class="demo-tab__text">
      删除该目录后重新构建，页签不再出现——扩展是构建期合并，不是运行时远程组件。
    </p>
  </div>
</template>

<style scoped>
.demo-tab {
  padding: 8px 0;
}
.demo-tab__title {
  font-size: 13px;
  font-weight: 600;
  color: #111827;
  margin-bottom: 6px;
}
.demo-tab__text {
  margin: 0 0 6px;
  font-size: 12px;
  line-height: 1.7;
  color: #6b7280;
}
.demo-tab__text code {
  font-family: ui-monospace, monospace;
  background: rgba(0, 0, 0, 0.05);
  padding: 1px 4px;
  border-radius: 3px;
}
</style>
