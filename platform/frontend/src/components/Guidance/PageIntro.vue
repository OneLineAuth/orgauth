<script setup lang="ts">
/**
 * 页面顶部「这页是干什么的」
 *
 * 默认折叠：不抢业务内容的视线；展开后固定三段——解决什么问题 / 关键概念 / 注意什么。
 * 文案由各页面传入，措辞以 docs/使用文档/平台全貌_v1.0.md 为准。
 */
import { ref } from 'vue'

const open = ref(false)
</script>

<template>
  <div class="page-intro">
    <button
      type="button"
      class="page-intro__toggle"
      :aria-expanded="open"
      @click="open = !open"
    >
      <span class="page-intro__icon" aria-hidden="true">?</span>
      <span class="page-intro__label">这页是干什么的</span>
      <span class="page-intro__hint">{{ open ? '收起' : '展开' }}</span>
      <span class="page-intro__chevron" :class="{ 'is-open': open }" aria-hidden="true">▾</span>
    </button>

    <div v-show="open" class="page-intro__body">
      <div v-if="$slots.problem" class="page-intro__row">
        <span class="page-intro__key">解决什么问题</span>
        <span class="page-intro__text"><slot name="problem" /></span>
      </div>
      <div v-if="$slots.concept" class="page-intro__row">
        <span class="page-intro__key">关键概念</span>
        <span class="page-intro__text"><slot name="concept" /></span>
      </div>
      <div v-if="$slots.caution" class="page-intro__row">
        <span class="page-intro__key">注意什么</span>
        <span class="page-intro__text"><slot name="caution" /></span>
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
.page-intro {
  flex: none;
  padding: 0 24px;
  background: #f8fafc;
  border-bottom: 1px solid #eef0f3;
}

.page-intro__toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 7px 0;
  border: 0;
  background: transparent;
  color: #4b5563;
  font-size: 12.5px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;

  &:hover {
    color: #1d4ed8;
  }
}

.page-intro__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #e0e7ff;
  color: #1d4ed8;
  font-size: 11px;
  font-weight: 700;
}

.page-intro__label {
  font-weight: 500;
}

.page-intro__hint {
  color: #9ca3af;
  font-size: 11px;
}

.page-intro__chevron {
  margin-left: auto;
  color: #9ca3af;
  font-size: 10px;
  transition: transform 0.15s;

  &.is-open {
    transform: rotate(180deg);
  }
}

.page-intro__body {
  padding: 0 0 10px 22px;
}

.page-intro__row {
  display: flex;
  gap: 10px;
  padding: 3px 0;
  font-size: 12px;
  line-height: 1.7;
}

.page-intro__key {
  flex: 0 0 76px;
  color: #9ca3af;
}

.page-intro__text {
  color: #4b5563;
}
</style>
