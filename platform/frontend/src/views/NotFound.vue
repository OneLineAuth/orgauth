<script setup lang="ts">
import { useRouter } from 'vue-router'

const router = useRouter()
</script>

<template>
  <section class="page">
    <div class="page__body">
      <div class="state-block state-block--empty">
        <div class="state-block__title">页面不存在</div>
        <div class="state-block__desc">链接可能已失效，或该页面在当前版本未开放。</div>
        <el-button size="small" type="primary" @click="router.push('/org')">回到组织架构</el-button>
      </div>
    </div>
  </section>
</template>
