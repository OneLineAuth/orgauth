<script setup lang="ts">
/**
 * 首次登录引导（4 步）。
 *
 * 每步只有一句话解释 + 一个「去这里」：
 *  - 跳过：写入 orgauth.onboarding.completed，之后不再自动弹；
 *  - 去这里：写入完成标记，跳到对应页面；
 *  - 重看：由 App 的「帮助」菜单调用 open()，不读写其他状态。
 */
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { markOnboardingCompleted } from './onboarding'

interface GuideStep {
  title: string
  summary: string
  pageLabel: string
  path: string
}

const steps: GuideStep[] = [
  {
    title: '组织架构',
    summary:
      '这是授权挂载点，不是通讯录。集团、电厂、部门、班组先在这里建出来，权限才有地方挂。',
    pageLabel: '组织架构',
    path: '/org'
  },
  {
    title: '人员管理',
    summary:
      '一人可有多条任职，任职有起止时间。系统记的是“张伟在 2024-01 至 2025-03 担任燃料部主任”，不是“他属于燃料部”。',
    pageLabel: '人员管理',
    path: '/person'
  },
  {
    title: 'AI 沙箱试算',
    summary:
      '试一次判定：选人（或 AI 工具）、选对象、点开始检查，看结论是允许还是不允许、要不要审批、配额够不够。',
    pageLabel: 'AI 沙箱试算',
    path: '/sandbox'
  },
  {
    title: '组织变更',
    summary:
      '一次调整，所有系统跟着变。拆分、合并、撤销、迁移都从这里走；提交后还要执行才会生效。',
    pageLabel: '组织变更',
    path: '/change'
  }
]

const router = useRouter()
const visible = ref(false)
const stepIndex = ref(0)

const current = computed(() => steps[stepIndex.value])
const isLast = computed(() => stepIndex.value === steps.length - 1)

/** 供「帮助」菜单重看：每次从第 1 步开始 */
function open(): void {
  stepIndex.value = 0
  visible.value = true
}

function closeWithMark(): void {
  markOnboardingCompleted()
  visible.value = false
}

function skip(): void {
  closeWithMark()
}

function next(): void {
  if (isLast.value) {
    closeWithMark()
    return
  }
  stepIndex.value += 1
}

function prev(): void {
  if (stepIndex.value > 0) stepIndex.value -= 1
}

function go(): void {
  const target = current.value.path
  closeWithMark()
  void router.push(target)
}

defineExpose({ open })
</script>

<template>
  <el-dialog
    v-model="visible"
    width="600px"
    class="onboarding-dialog"
    :close-on-click-modal="false"
    :close-on-press-escape="false"
    :show-close="false"
    append-to-body
  >
    <template #header>
      <div class="onboarding__head">
        <div>
          <div class="onboarding__eyebrow">第一次使用组织权限底座</div>
          <div class="onboarding__title">4 步看懂平台</div>
        </div>
        <div class="onboarding__counter">第 {{ stepIndex + 1 }} / {{ steps.length }} 步</div>
      </div>
    </template>

    <div class="onboarding__step">
      <div class="onboarding__index">{{ stepIndex + 1 }}</div>
      <div class="onboarding__main">
        <h3 class="onboarding__step-title">{{ current.title }}</h3>
        <p class="onboarding__summary">{{ current.summary }}</p>
        <el-button type="primary" plain size="small" @click="go">
          去这里 · {{ current.pageLabel }}
        </el-button>
      </div>
    </div>

    <div class="onboarding__dots" aria-hidden="true">
      <span
        v-for="(s, i) in steps"
        :key="s.title"
        class="onboarding__dot"
        :class="{ 'is-active': i === stepIndex, 'is-done': i < stepIndex }"
      />
    </div>

    <template #footer>
      <div class="onboarding__footer">
        <el-button text @click="skip">跳过</el-button>
        <span class="onboarding__spacer" />
        <el-button :disabled="stepIndex === 0" @click="prev">上一步</el-button>
        <el-button v-if="!isLast" type="primary" @click="next">下一步</el-button>
        <el-button v-else type="primary" @click="next">完成</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped lang="scss">
.onboarding__head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 12px;
}

.onboarding__eyebrow {
  font-size: 11px;
  color: #9ca3af;
  letter-spacing: 0.4px;
}

.onboarding__title {
  margin-top: 2px;
  font-size: 18px;
  font-weight: 600;
  color: #111827;
}

.onboarding__counter {
  font-size: 12px;
  color: #6b7280;
  white-space: nowrap;
}

.onboarding__step {
  display: flex;
  gap: 14px;
  padding: 8px 2px 2px;
}

.onboarding__index {
  flex: 0 0 34px;
  height: 34px;
  border-radius: 50%;
  background: #eff6ff;
  color: #1d4ed8;
  font-size: 15px;
  font-weight: 700;
  line-height: 34px;
  text-align: center;
}

.onboarding__main {
  min-width: 0;
}

.onboarding__step-title {
  margin: 2px 0 6px;
  font-size: 15px;
  font-weight: 600;
  color: #111827;
}

.onboarding__summary {
  margin: 0 0 14px;
  font-size: 13px;
  line-height: 1.8;
  color: #4b5563;
}

.onboarding__dots {
  display: flex;
  gap: 6px;
  padding: 16px 0 2px 48px;
}

.onboarding__dot {
  width: 22px;
  height: 4px;
  border-radius: 999px;
  background: #e5e7eb;

  &.is-done {
    background: #bfdbfe;
  }

  &.is-active {
    background: #1d4ed8;
  }
}

.onboarding__footer {
  display: flex;
  align-items: center;
  gap: 6px;
}

.onboarding__spacer {
  flex: 1;
}
</style>
