<script setup lang="ts">
/**
 * 无权限页（403）
 *
 * 契约 §0.3：403 → 无权限页。
 * 必须显示**缺少的权限点编码**，否则管理员无从配起（"你没有权限"是最没用的报错）。
 */
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { useActAsStore } from '@/stores/actAs'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const actAs = useActAsStore()

const perm = computed(() => (typeof route.query.perm === 'string' ? route.query.perm : ''))
const from = computed(() => (typeof route.query.from === 'string' ? route.query.from : ''))
const isActing = computed(() => Boolean(auth.me?.act_as))

function goBack(): void {
  if (window.history.length > 1) router.back()
  else void router.replace('/')
}

async function backToAdmin(): Promise<void> {
  try {
    await actAs.backToAdmin()
    ElMessage.success('已回到管理员身份')
    window.setTimeout(() => window.location.reload(), 250)
  } catch (e) {
    ElMessage.error((e as Error).message || '回到管理员失败')
  }
}

function onLogout(): void {
  const url = auth.logout()
  if (url) window.location.assign(url)
  else void router.replace({ name: 'login' })
}
</script>

<template>
  <div class="forbidden">
    <div class="forbidden__card">
      <div class="forbidden__code">403</div>
      <h1 class="forbidden__title">没有访问该页面的权限</h1>

      <div v-if="perm" class="forbidden__perm">
        需要的权限点：<code>{{ perm }}</code>
      </div>
      <div v-else class="forbidden__perm">当前账号未被授予该资源权限。</div>

      <p class="forbidden__desc">
        请联系平台管理员在「角色权限」中为你的角色补充上述权限点，或向部门负责人申请临时授权。
        权限变更后重新登录即可生效。
      </p>

      <div class="forbidden__actions">
        <el-button v-if="isActing" size="small" type="warning" @click="backToAdmin">
          回到管理员
        </el-button>
        <el-button size="small" @click="goBack">返回上一页</el-button>
        <el-button size="small" type="primary" @click="router.replace('/org')">回到组织架构</el-button>
        <el-button size="small" text @click="onLogout">切换账号</el-button>
      </div>

      <div v-if="from" class="forbidden__from">来源：{{ from }}</div>
    </div>
  </div>
</template>

<style scoped lang="scss">
.forbidden {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100vh;
  background: #f8fafc;
}

.forbidden__card {
  width: 520px;
  padding: 36px;
  background: #fff;
  border-radius: 12px;
  box-shadow: 0 8px 30px rgba(15, 23, 42, 0.06);
}

.forbidden__code {
  font-size: 40px;
  font-weight: 700;
  color: #f59e0b;
  line-height: 1;
}

.forbidden__title {
  margin: 12px 0 16px;
  font-size: 18px;
  color: #111827;
}

.forbidden__perm {
  padding: 10px 12px;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 6px;
  font-size: 13px;
  color: #92400e;

  code {
    font-family: ui-monospace, monospace;
    background: rgba(0, 0, 0, 0.06);
    padding: 1px 5px;
    border-radius: 3px;
  }
}

.forbidden__desc {
  margin: 14px 0 20px;
  font-size: 13px;
  line-height: 1.7;
  color: #6b7280;
}

.forbidden__actions {
  display: flex;
  gap: 8px;
}

.forbidden__from {
  margin-top: 16px;
  font-size: 11px;
  color: #9ca3af;
  word-break: break-all;
}
</style>
