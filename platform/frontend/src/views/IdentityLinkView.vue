<script setup lang="ts">
/**
 * 身份映射：外部账号 -> 人员 / 租户 / 管理端角色。
 *
 * 一句话：平台认“人”，外部系统认“账号”，这里配置两者的对照关系。
 * 网关按 issuer + username（或 issuer + sub）解析；这里只维护映射，不保存 IdP 密码。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { createIdentityLink, listIdentityLinks, updateIdentityLink } from '@/api'
import type { IdentityLink, IdentityLinkPayload } from '@/types'
import PageIntro from '@/components/Guidance/PageIntro.vue'
import TermTooltip from '@/components/Guidance/TermTooltip.vue'
import EmptyState from '@/components/Guidance/EmptyState.vue'
import PagerBar from '@/components/Pagination/PagerBar.vue'
import { useAuthStore } from '@/stores/auth'
import { PERMISSIONS } from '@/auth/permissions'
import { formatDateTime } from '@/utils/datetime'
import { formatErrorDetail } from '@/utils/error'
import TimeScopeNotice from '@/components/TimeMachine/TimeScopeNotice.vue'

const auth = useAuthStore()
const rows = ref<IdentityLink[]>([])
const loading = ref(false)
const saving = ref(false)
const dialogVisible = ref(false)
const editing = ref<IdentityLink | null>(null)

/** 后端账号映射接口只有 limit（无 page/size），前端本地分页；每页条数支持 10/20/50 */
const pageSize = ref(20)
const page = ref(1)
const pagedRows = computed(() => {
  const start = (page.value - 1) * pageSize.value
  return rows.value.slice(start, start + pageSize.value)
})

function onPageSizeChange(size: number): void {
  pageSize.value = size
  page.value = 1
}

const canEdit = computed(() => auth.can(PERMISSIONS.ROLE_UPDATE))
const issuerDefault = 'http://localhost:18090/realms/orgauth'

const form = reactive<IdentityLinkPayload>({
  issuer: issuerDefault,
  external_subject: '',
  external_username: '',
  party_id: '',
  admin_role: 'tenant_admin',
  is_active: true
})

const roleOptions = [
  { value: 'tenant_admin', label: 'tenant_admin（租户管理员）' },
  { value: 'platform_admin', label: 'platform_admin（平台管理员）' },
  { value: 'operator', label: 'operator（变更操作员）' },
  { value: 'auditor', label: 'auditor（只读审计）' }
]

async function load(): Promise<void> {
  loading.value = true
  try {
    rows.value = await listIdentityLinks(200)
    if (page.value > 1 && (page.value - 1) * pageSize.value >= rows.value.length) page.value = 1
  } catch (e) {
    ElMessage.error(formatErrorDetail(e, '加载身份映射失败'))
  } finally {
    loading.value = false
  }
}

function openCreate(): void {
  editing.value = null
  form.issuer = issuerDefault
  form.external_subject = ''
  form.external_username = ''
  form.party_id = ''
  form.admin_role = 'tenant_admin'
  form.is_active = true
  dialogVisible.value = true
}

function openEdit(row: IdentityLink): void {
  editing.value = row
  form.issuer = row.issuer
  form.external_subject = row.external_subject ?? ''
  form.external_username = row.external_username
  form.party_id = row.party_id
  form.admin_role = row.admin_role
  form.is_active = row.is_active
  dialogVisible.value = true
}

async function submit(): Promise<void> {
  if (!form.issuer.trim() || !form.external_username.trim()
      || !form.party_id.trim() || !form.admin_role) {
    ElMessage.warning('issuer、用户名、party_id、角色必填')
    return
  }
  saving.value = true
  try {
    if (editing.value) {
      await updateIdentityLink(editing.value.link_id, { ...form })
      ElMessage.success('映射已更新')
    } else {
      await createIdentityLink({ ...form })
      ElMessage.success('映射已创建')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error(formatErrorDetail(e, '保存失败'))
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="page">
    <div class="page__header">
      <div class="page__heading">
        <h1 class="page__title">身份映射</h1>
        <TimeScopeNotice />
        <div class="page__desc">
          平台认“人”，外部系统认“账号”，这里配置两者的对照关系
        </div>
      </div>
      <el-button v-if="canEdit" type="primary" size="small" @click="openCreate">新增映射</el-button>
    </div>

    <PageIntro>
      <template #problem>
        外部系统只认账号，平台只认人。把账号对到人，登录和接口调用才能落到同一条任职、同一套权限上。
      </template>
      <template #concept>
        一条映射 = 身份源（issuer）+ 外部唯一标识（external_subject）+ 可读账号（external_username）→ 人员 party_id；可选管理端角色。
      </template>
      <template #caution>
        签发方必须与令牌里的 iss 完全一致（localhost 和 127.0.0.1 也算不同）；换 IdP、换域名后要同步改这里，否则会 403。
      </template>
    </PageIntro>

    <div class="page__body">
      <div class="card identity-card">
        <div class="identity-explain">
          <div class="identity-explain__lead">
            <strong>平台认“人”，外部系统认“账号”</strong>
            <span>这里配置两者的对照关系；平台只保存“账号 → 人”，不保存外部系统密码。</span>
          </div>
          <div class="identity-explain__cases">
            <div class="identity-explain__case">
              <span class="identity-explain__tag">IdP 登录</span>
              <span><code>issuer</code> + <code>external_subject</code> → 人</span>
              <span class="identity-explain__desc">OIDC 的 iss + sub 最稳定，换用户名也不用改映射。</span>
            </div>
            <div class="identity-explain__case">
              <span class="identity-explain__tag">业务系统调用</span>
              <span><code>issuer</code> + <code>external_username</code> → 人</span>
              <span class="identity-explain__desc">老系统只能传账号名时，用可读账号兜底。</span>
            </div>
            <div class="identity-explain__case">
              <span class="identity-explain__tag">外部管理员</span>
              <span><code>admin_role</code> 决定管理端角色</span>
              <span class="identity-explain__desc">tenant_admin / platform_admin / operator / auditor。</span>
            </div>
          </div>
        </div>

        <el-alert
          class="page__alert"
          type="info"
          :closable="false"
          show-icon
          title="issuer 必须与 Token 的 iss 完全一致"
          description="localhost 与 127.0.0.1 被视为不同 issuer；生产环境请使用固定域名（如 oidc:corp / ad:group）。未命中映射的用户会被网关拒绝（403）。"
        />

        <table class="data-table identity-table">
          <thead>
            <tr>
              <th>
                issuer
                <TermTooltip
                  term="issuer（身份源标识）"
                  definition="这条账号属于哪个外部身份源。必须与令牌里的 iss 完全一致。"
                  example="oidc:corp、ad:group、http://localhost:18090/realms/orgauth"
                />
              </th>
              <th>
                external_username
                <TermTooltip
                  term="external_username（可读账号）"
                  definition="外部系统里能看懂、能人工核对的登录名，用于 issuer + 账号 的解析。"
                  example="zhangwei、liuli@corp"
                />
              </th>
              <th>人员 party_id</th>
              <th>管理端角色</th>
              <th>状态</th>
              <th>更新时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="x in pagedRows" :key="x.link_id">
              <td class="identity-issuer">{{ x.issuer }}</td>
              <td><code>{{ x.external_username }}</code></td>
              <td><code>{{ x.party_id }}</code></td>
              <td>{{ roleOptions.find((r) => r.value === x.admin_role)?.label || x.admin_role }}</td>
              <td>
                <span class="badge" :class="x.is_active ? 'badge--green' : 'badge--gray'">
                  {{ x.is_active ? '启用' : '停用' }}
                </span>
              </td>
              <td>{{ formatDateTime(x.updated_at) }}</td>
              <td>
                <el-button v-if="canEdit" size="small" text type="primary" @click="openEdit(x)">编辑</el-button>
                <span v-else class="identity-readonly">只读</span>
              </td>
            </tr>
            <tr v-if="!loading && !rows.length">
              <td colspan="7">
                <EmptyState
                  compact
                  title="还没有账号映射"
                  reason="还没有配置任何登录账号与人员的对应关系，或列表加载失败。"
                  next="点右上角「新增映射」，填签发方、登录用户名和人员；签发方必须与令牌完全一致。"
                />
              </td>
            </tr>
          </tbody>
        </table>

        <PagerBar
          v-model:page="page"
          :total="rows.length"
          :size="pageSize"
          @update:size="onPageSizeChange"
        />
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editing ? '编辑身份映射' : '新增身份映射'" width="560px">
      <el-form label-width="110px" label-position="left">
        <el-form-item>
          <template #label>
            issuer
            <TermTooltip
              term="issuer（身份源标识）"
              definition="外部身份源标识。必须与登录令牌里的 iss 完全一致，localhost 与 127.0.0.1 也算不同。"
              example="oidc:corp / ad:group"
            />
          </template>
          <el-input v-model="form.issuer" placeholder="如 oidc:corp / ad:group / http://localhost:18090/realms/orgauth" />
          <div class="identity-form-hint">建议用稳定的域名或短标识；换 IdP 时要同步改这里。</div>
        </el-form-item>
        <el-form-item>
          <template #label>
            external_username
            <TermTooltip
              term="external_username（可读账号）"
              definition="外部系统里能看懂、能人工核对的登录名；业务系统只传账号名时用它解析到人。"
              example="zhangwei、liuli@corp"
            />
          </template>
          <el-input v-model="form.external_username" :disabled="!!editing" placeholder="如 zhangwei / Keycloak preferred_username" />
          <div class="identity-form-hint">建好后不可改：账号换了请新建映射，不要复用旧行。</div>
        </el-form-item>
        <el-form-item>
          <template #label>
            external_subject
            <TermTooltip
              term="external_subject（外部唯一标识）"
              definition="身份源里不会变的唯一 ID（OIDC 的 sub）；有它时优先按它匹配，比用户名稳定。"
              example="248289761001（OIDC sub）"
            />
          </template>
          <el-input v-model="form.external_subject" placeholder="可选；OIDC sub，用于更稳定的映射" />
          <div class="identity-form-hint">可留空；OIDC 接入建议填 iss + sub。</div>
        </el-form-item>
        <el-form-item label="人员 party_id">
          <el-input v-model="form.party_id" placeholder="例如 P-ACME-MGR" />
        </el-form-item>
        <el-form-item label="管理端角色">
          <el-select v-model="form.admin_role" style="width: 100%">
            <el-option v-for="r in roleOptions" :key="r.value" :label="r.label" :value="r.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.is_active" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button size="small" @click="dialogVisible = false">取消</el-button>
        <el-button size="small" type="primary" :loading="saving" @click="submit">保存</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped lang="scss">
.identity-card {
  padding: 16px;
}

.identity-explain {
  margin-bottom: 14px;
  padding: 14px 16px;
  border: 1px solid #dbeafe;
  border-radius: 8px;
  background: linear-gradient(180deg, #f8fbff 0%, #ffffff 100%);
}

.identity-explain__lead {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 10px;
  font-size: 13px;
  color: #1f2937;

  strong {
    color: #1d4ed8;
    font-size: 14px;
  }

  span {
    color: #6b7280;
    font-size: 12px;
  }
}

.identity-explain__cases {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  margin-top: 12px;
}

.identity-explain__case {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px 12px;
  border-radius: 6px;
  background: #fff;
  border: 1px solid #eef2f7;
  font-size: 12px;
  color: #374151;
}

.identity-explain__tag {
  align-self: flex-start;
  padding: 1px 6px;
  border-radius: 999px;
  background: #e0e7ff;
  color: #1d4ed8;
  font-size: 11px;
}

.identity-explain__desc {
  color: #9ca3af;
  font-size: 11px;
}

.identity-table {
  margin-top: 12px;
}

.identity-form-hint {
  margin-top: 4px;
  font-size: 12px;
  color: #9ca3af;
}

.identity-issuer {
  max-width: 280px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  color: #4b5563;
}

.identity-empty {
  text-align: center;
  color: #9ca3af;
  padding: 20px 0;
}

.identity-readonly {
  color: #9ca3af;
  font-size: 12px;
}
</style>
