<script setup lang="ts">
/**
 * 示例扩展：导航项（插槽 nav.items）
 *
 * 只渲染一个链接，不接管导航栏；平台决定插槽位置与权限门禁（仅管理端显示）。
 */
import { RouterLink } from 'vue-router'
</script>

<template>
  <RouterLink
    to="/role"
    class="app__nav-item"
    active-class="is-active"
    data-extension="demo-nav-item"
  >
    扩展入口
  </RouterLink>
</template>
