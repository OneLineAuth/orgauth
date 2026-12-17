<script setup lang="ts">
/**
 * OrgTreeSelect —— 组织树下拉选择器。
 *
 * <p>所有“选部门”的弹窗（新建部门上级、调岗目标部门等）复用同一个
 * {@link OrgTree}：逐级懒加载、每级可折叠、关键字筛选保留完整上级路径并高亮。
 * 不再使用把所有节点拍平成 el-option 的 el-select —— 那种做法在懒加载下只有根节点，
 * 打开就是“无数据”，也无法按层级展开。</p>
 */
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import type { OrgTreeNode, ViewCode } from '@/types'
import { useOrgTreeStore } from '@/stores/orgTree'
import OrgTree from './index.vue'

interface Props {
  modelValue?: string | null
  viewCode?: ViewCode | null
  placeholder?: string
  disabled?: boolean
  clearable?: boolean
  /** 不能选择的节点（例如调岗时的当前主职部门） */
  excludeIds?: string[]
  /** 树滚动区域的最大高度（百分比/px 均可）；默认 60vh，面板内部滚动，外部不撑破布局 */
  height?: string
}

const props = withDefaults(defineProps<Props>(), {
  modelValue: null,
  viewCode: null,
  placeholder: '请选择部门',
  disabled: false,
  clearable: true,
  excludeIds: () => [],
  height: '60vh'
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: string | null): void
  (e: 'change', node: OrgTreeNode | null): void
}>()

const orgStore = useOrgTreeStore()
const visible = ref(false)

const selectedNode = computed(() => orgStore.findNode(props.modelValue))
const displayText = computed(
  () => selectedNode.value?.org_name || props.modelValue || props.placeholder
)

function onSelect(node: OrgTreeNode): void {
  if (props.excludeIds.includes(node.org_unit_id)) {
    ElMessage.warning('该部门不能作为当前操作的目标，请选择其他部门')
    return
  }
  emit('update:modelValue', node.org_unit_id)
  emit('change', node)
  visible.value = false
}

function clear(): void {
  emit('update:modelValue', null)
  emit('change', null)
  visible.value = false
}

function onPopoverShow(): void {
  // 打开时确保视图已解析；OrgTree 未加载时会自行取根节点（depth=1），
  // 不预拉全量，展开哪一级才请求哪一级的 parent_id。
  void orgStore.ensureView()
}
</script>

<template>
  <el-popover
    v-model:visible="visible"
    placement="bottom-start"
    :width="420"
    trigger="click"
    :disabled="props.disabled"
    popper-class="org-tree-select__popper"
    @show="onPopoverShow"
  >
    <template #reference>
      <div
        class="org-tree-select"
        :class="{ 'is-disabled': props.disabled, 'is-empty': !props.modelValue }"
        role="combobox"
        :aria-expanded="visible"
        :tabindex="props.disabled ? -1 : 0"
      >
        <span class="org-tree-select__text">{{ displayText }}</span>
        <span
          v-if="props.clearable && props.modelValue && !props.disabled"
          class="org-tree-select__clear"
          title="清空（不选=顶级部门）"
          @click.stop="clear"
        >
          ×
        </span>
        <span v-else class="org-tree-select__caret">▾</span>
      </div>
    </template>

    <div class="org-tree-select__panel">
      <div class="org-tree-select__hint">
        默认不选 = 顶级部门；点箭头（▸）逐级展开，展开时才加载下一级；列表内部可滚动。
      </div>
      <OrgTree
        :view-code="props.viewCode"
        :selected-id="props.modelValue ?? null"
        :height="props.height"
        :show-view-select="false"
        searchable
        @select="onSelect"
      />
      <div class="org-tree-select__footer">
        <el-button size="small" text @click="clear">不选（作为顶级部门）</el-button>
      </div>
    </div>
  </el-popover>
</template>

<style scoped lang="scss">
.org-tree-select {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  min-height: 32px;
  padding: 0 10px;
  box-sizing: border-box;
  border: 1px solid #dcdfe6;
  border-radius: 4px;
  background: #fff;
  color: #303133;
  font-size: 13px;
  cursor: pointer;
  transition: border-color 0.15s ease;

  &:hover,
  &:focus {
    border-color: #409eff;
    outline: none;
  }

  &.is-empty {
    color: #a8abb2;
  }

  &.is-disabled {
    background: #f5f7fa;
    color: #c0c4cc;
    cursor: not-allowed;
  }
}

.org-tree-select__text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.org-tree-select__clear,
.org-tree-select__caret {
  flex: none;
  color: #909399;
  font-size: 12px;
}

.org-tree-select__clear:hover {
  color: #f56c6c;
}

.org-tree-select__panel {
  display: flex;
  flex-direction: column;
  gap: 6px;
  /* 树自己 max-height: 60vh 内滚动；面板整体再封顶，任何情况下都不撑破弹窗布局 */
  max-height: 72vh;
  overflow: hidden;
}

.org-tree-select__panel :deep(.org-tree) {
  min-height: 180px;
}

.org-tree-select__hint {
  padding: 0 2px 2px;
  color: #909399;
  font-size: 12px;
  line-height: 1.5;
}

.org-tree-select__footer {
  display: flex;
  justify-content: flex-end;
  border-top: 1px solid #f0f2f5;
  padding-top: 4px;
}
</style>
