<script setup lang="ts">
/**
 * 时点覆盖标识（兜底：不许沉默）
 *
 * 2026-11-19 虚机实测：时光机只覆盖了组织树与 /check，人员/岗位/角色分配列表
 * 仍显示今天的数据。修完三个接口后，仍有部分"列表/详情"页不随时点变化——
 * 如果不标注，客户切到历史时点会误以为整页数据都是当时的。
 *
 * 使用约束：
 *  - 只在**不支持时点**的页面用：`<TimeScopeNotice />`（默认 temporal=false）；
 *  - 页面已经按 as_of 查询时不要用，或显式 `:temporal="true"`（永远不显示）；
 *  - 只在历史/未来模式显示，实时模式下不占版面。
 */
import { computed } from 'vue'
import { useTimeMachineStore } from '@/stores/timeMachine'

const props = withDefaults(defineProps<{ temporal?: boolean }>(), { temporal: false })
const tm = useTimeMachineStore()

const visible = computed(() => !props.temporal && tm.readOnly)
</script>

<template>
  <span
    v-if="visible"
    class="time-point--history time-scope-notice"
    title="本页数据是系统当前状态，不随顶部时光机选择的时点回溯"
  >
    此页显示当前状态，不受时光机影响
  </span>
</template>

<style scoped>
.time-scope-notice {
  margin-left: 8px;
  vertical-align: middle;
  white-space: nowrap;
}
</style>
