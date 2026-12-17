/**
 * 接口路径登记表（单一事实源）
 *
 * status：
 *  - FROZEN ：《P0 接口契约 v1.0》已冻结字段名与语义，可直接联调
 *  - PENDING ：契约 §8 明确"仍未冻结"，前端**不得依赖**，返回 `PendingContract`
 *
 * 规则：业务代码不得出现接口字符串，只能从这里取。
 */
export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'

export type ContractStatus = 'FROZEN' | 'PENDING'

export interface EndpointDef {
  method: HttpMethod
  path: string
  status: ContractStatus
  /** 契约章节 */
  contract: string
  /** 缺口编号（对应 docs/原型差距与设计补齐清单.md §4） */
  gapId?: string
  note?: string
}

export const API = {
  // ---------------- 契约 §1 认证 ----------------
  authMe: {
    method: 'GET',
    path: '/api/v1/auth/me',
    status: 'FROZEN',
    contract: '§1',
    note: '登录后第一跳，决定菜单与按钮可见性；返回 policy_version'
  } as EndpointDef,

  authLogin: {
    method: 'POST',
    path: '/api/v1/auth/login',
    status: 'FROZEN',
    contract: 'V1.0-admin-auth',
    note: '本地管理员 fallback；仅 mode=local 时启用'
  } as EndpointDef,

  authDemoLogin: {
    method: 'POST',
    path: '/api/v1/auth/demo-login',
    status: 'FROZEN',
    contract: 'demo-login',
    note: '演示环境一键登录；仅 ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED=true 且本地管理员凭据齐备时可用'
  } as EndpointDef,

  // 管理员代看（Act as）：选择器 / 切换 / 回到管理员。
  // 前端不传目标身份头给这三个接口，避免"切换"被当成"以旧身份再切换"。
  actAsCandidates: {
    method: 'GET',
    path: '/api/v1/auth/act-as',
    status: 'FROZEN',
    contract: 'V1.0-act-as',
    note: '返回开关与管理员可见范围内的人员；enabled=false 时前端隐藏入口'
  } as EndpointDef,
  actAsEnter: {
    method: 'POST',
    path: '/api/v1/auth/act-as',
    status: 'FROZEN',
    contract: 'V1.0-act-as',
    note: '切换查看身份；写 ACT_AS_SWITCH / ENTER 审计'
  } as EndpointDef,
  actAsExit: {
    method: 'DELETE',
    path: '/api/v1/auth/act-as',
    status: 'FROZEN',
    contract: 'V1.0-act-as',
    note: '回到管理员；写 ACT_AS_SWITCH / EXIT 审计'
  } as EndpointDef,

  // ---------------- v1.5 P2/P3 系统外观配置（免鉴权，登录页可读） ----------------
  systemBranding: {
    method: 'GET',
    path: '/api/v1/system/branding',
    status: 'FROZEN',
    contract: 'v1.5 P2 白标',
    note: '产品名/Logo/主色/登录页文案/页脚；缺省=出厂默认值，改配置重启即生效，无需重构建前端'
  } as EndpointDef,
  systemUiConfig: {
    method: 'GET',
    path: '/api/v1/system/ui-config',
    status: 'FROZEN',
    contract: 'v1.5 P3 档1 配置驱动',
    note: '字段标签/列表列显隐/字典项；纯展示元数据'
  } as EndpointDef,
  systemAuthConfig: {
    method: 'GET',
    path: '/api/v1/system/auth-config',
    status: 'FROZEN',
    contract: 'v1.6 运行时认证配置',
    note: 'auth_mode=local|oidc + oidc 客户端参数；免鉴权，登录页渲染前读取；取代 VITE_AUTH_MODE'
  } as EndpointDef,

  // ---------------- 契约 §2 组织树 ----------------
  orgTree: {
    method: 'GET',
    path: '/api/v1/org-tree',
    status: 'FROZEN',
    contract: '§2',
    note: '扁平节点列表 + has_children；支持 parent_id / depth(≤3) 懒加载'
  } as EndpointDef,

  // ---------------- 架构视图配置（org_view_definition 管理端） ----------------
  orgViewList: {
    method: 'GET',
    path: '/api/v1/org-views',
    status: 'FROZEN',
    contract: 'V1.0-org-view',
    note: '视图下拉唯一数据源；字段 view_code / view_name / is_active / allowed_org_natures / membership_carrier'
  } as EndpointDef,
  orgViewCreate: {
    method: 'POST',
    path: '/api/v1/org-views',
    status: 'FROZEN',
    contract: 'V1.0-org-view',
    note: 'view_code 必须匹配 ^[A-Z][A-Z0-9_]*$ 且租户内唯一；重复 409 TS-ORG-1006'
  } as EndpointDef,
  orgViewUpdate: {
    method: 'PUT',
    path: '/api/v1/org-views/{viewCode}',
    status: 'FROZEN',
    contract: 'V1.0-org-view',
    note: 'view_code 不可改；停用仍有节点的视图 409 TS-ORG-1007（data.node_count）'
  } as EndpointDef,

  // ---------------- 契约 §3 组织单元 ----------------
  orgUnitGet: { method: 'GET', path: '/api/v1/org-units/{id}', status: 'FROZEN', contract: '§3' } as EndpointDef,
  orgUnitCreate: { method: 'POST', path: '/api/v1/org-units', status: 'FROZEN', contract: '§3' } as EndpointDef,
  orgUnitUpdate: {
    method: 'PUT',
    path: '/api/v1/org-units/{id}',
    status: 'FROZEN',
    contract: '§3',
    note: '仅允许改 org_name / legal_entity_id / ext；org_code 不可改'
  } as EndpointDef,

  // 组织下当前任职与在职人数：由 authz 提供（org 不跨 schema 读 authz_assignment_snapshot）。
  // 前缀用 /org-assignments 而不是 /assignments：后者是 assign 服务的写接口（POST 建任职 / PUT /
  // POST {id}/end），共用前缀会让代理按前缀把 assign 的写请求劫持到 authz。
  orgAssignments: {
    method: 'GET',
    path: '/api/v1/org-assignments',
    status: 'FROZEN',
    contract: 'V1.0-org-assignment',
    note: 'org_unit_id 必填，as_of 可选；返回该组织在时点上的当前任职（人员/主任职/生效区间）'
  } as EndpointDef,

  /** 批量在职人数：列表页一次问当前页所有节点。 */
  orgAssignmentCounts: {
    method: 'GET',
    path: '/api/v1/org-assignments/count',
    status: 'FROZEN',
    contract: 'V1.0-org-assignment',
    note: 'org_unit_ids 逗号分隔；返回 {"counts":{orgId:n}}，无任职的组织为 0；空参数 400'
  } as EndpointDef,

  // ---------------- 契约 §4–§5 变更 ----------------
  changePreview: {
    method: 'POST',
    path: '/api/v1/org-changes/preview',
    status: 'FROZEN',
    contract: '§4',
    note: '只读、幂等、不落库'
  } as EndpointDef,
  changeSubmit: {
    method: 'POST',
    path: '/api/v1/org-changes',
    status: 'FROZEN',
    contract: '§5',
    note: '提交：DRAFT → PENDING；409 TS-CNG-409 带 conflict_change_no'
  } as EndpointDef,
  changeExecute: {
    method: 'POST',
    path: '/api/v1/org-changes/{id}/execute',
    status: 'FROZEN',
    contract: '§5',
    note: '执行：PENDING → EXECUTING → EFFECTIVE；与提交是两个动作'
  } as EndpointDef,

  // ---------------- 契约 §6 角色权限 ----------------
  rolePermission: {
    method: 'GET',
    path: '/api/v1/roles/{id}/permissions',
    status: 'FROZEN',
    contract: '§6',
    note: '后端按 role_code 匹配；契约字段名仍为 {id}'
  } as EndpointDef,
  roleStatus: {
    method: 'GET',
    path: '/api/v1/roles/{roleCode}',
    status: 'FROZEN',
    contract: 'V1.0-role-lifecycle',
    note: '角色详情：permission_count / assignment_count，供页签角标显示人数'
  } as EndpointDef,
  roleImpact: {
    method: 'GET',
    path: '/api/v1/roles/{roleCode}/impact',
    status: 'FROZEN',
    contract: 'V1.0-role-impact',
    note: '保存前影响预览；只读，不递增 policy_version，人数快照缺失时返回 null + limitations'
  } as EndpointDef,

  // ---------------- 契约 V1.0 角色管理（列表 / 创建 / 复制） ----------------
  roleList: {
    method: 'GET',
    path: '/api/v1/roles',
    status: 'FROZEN',
    contract: 'V1.0-role-lifecycle',
    note: '租户内角色分页；keyword / active_only / page / size，字段 snake_case'
  } as EndpointDef,
  roleCreate: {
    method: 'POST',
    path: '/api/v1/roles',
    status: 'FROZEN',
    contract: 'V1.0-role-lifecycle',
    note: '新建角色：编码重复 409 TS-ROLE-1002，data.existing_code 带冲突编码'
  } as EndpointDef,
  roleDuplicate: {
    method: 'POST',
    path: '/api/v1/roles/{roleCode}/duplicate',
    status: 'FROZEN',
    contract: 'V1.0-role-lifecycle',
    note: '复制源角色当前生效的权限与范围策略；新编码重复 409 TS-ROLE-1002'
  } as EndpointDef,
  roleAssignments: {
    method: 'GET',
    path: '/api/v1/roles/{roleCode}/assignments',
    status: 'FROZEN',
    contract: 'V1.0-role-assignment',
    note: '角色已分配人员分页列表；page/size/includeHistory；items[] 含载体与人员/组织展示字段'
  } as EndpointDef,
  roleAssignmentRevoke: {
    method: 'DELETE',
    path: '/api/v1/roles/{roleCode}/assignments/{assignmentId}',
    status: 'FROZEN',
    contract: 'V1.0-role-assignment',
    note: '闭合分配关系（不物理删除）；幂等，已闭合时 already_closed=true；返回 policy_version'
  } as EndpointDef,

  // ---------------- ADR-019 v1.6 岗位管理（org 域） ----------------
  positionAdminList: {
    method: 'GET',
    path: '/api/v1/positions',
    status: 'FROZEN',
    contract: 'ADR-019 v1.6 / T4',
    note: '岗位分页：编码/名称/所属组织/在岗人数/状态；keyword / org_unit_id / active_only'
  } as EndpointDef,
  positionAdminEnabled: {
    method: 'GET',
    path: '/api/v1/positions/enabled',
    status: 'FROZEN',
    contract: 'ADR-019 v1.6 / T5',
    note: '启用中岗位下拉（按 org_unit_id 过滤），供入职/调岗/岗位授权使用'
  } as EndpointDef,
  positionAdminImpact: {
    method: 'GET',
    path: '/api/v1/positions/{positionId}/impact',
    status: 'FROZEN',
    contract: 'ADR-019 D4 / R4',
    note: '影响预览三数：在岗 N / 跨隔离单元 M / 空岗位 K + 岗位授权条数；只读'
  } as EndpointDef,
  positionAdminUnassigned: {
    method: 'GET',
    path: '/api/v1/positions/unassigned-assignments',
    status: 'FROZEN',
    contract: 'ADR-019 v1.6 / 验收 #14',
    note: '全租户「position_id 为空的在岗任职」清单 + total；只读，不写审计、不改判定'
  } as EndpointDef,
  positionAdminCreate: {
    method: 'POST',
    path: '/api/v1/positions',
    status: 'FROZEN',
    contract: 'ADR-019 v1.6 / T4',
    note: '新建岗位：编码租户内唯一且永不复用，重复 409 TS-ORG-1010'
  } as EndpointDef,
  positionAdminUpdate: {
    method: 'PUT',
    path: '/api/v1/positions/{positionId}',
    status: 'FROZEN',
    contract: 'ADR-019 v1.6 / T4',
    note: '编辑名称/job_family；编码与所属组织写入即锁定，变更走组织变更工单'
  } as EndpointDef,
  positionAdminDisable: {
    method: 'POST',
    path: '/api/v1/positions/{positionId}/disable',
    status: 'FROZEN',
    contract: 'ADR-019 D9 / P1',
    note: '阻断式停用：在岗>0 返回 409 TS-ORG-1008 + active_assignment_count；仍挂 POSITION 授权返回 409 TS-ORG-1009'
  } as EndpointDef,

  // ---------------- 契约 §7 /check（外部用，非前端） ----------------
  check: {
    method: 'POST',
    path: '/api/v1/check',
    status: 'FROZEN',
    contract: '§7',
    note: '仅供沙箱模拟器与联调调试；UI 权限走 /auth/me 的 permissions'
  } as EndpointDef,

  // ---------------- 契约 §9.1 工具网关（四步编排） ----------------
  aiToolInvoke: {
    method: 'POST',
    path: '/api/v1/ai/tools/{tool}/invoke',
    status: 'FROZEN',
    contract: '§9.1',
    note: '一次调用 = check → consume → 执行 → 落账；request_id 必填、由调用方生成且重试必须复用'
  } as EndpointDef,

  // ---------------- ADR-016 集合型授权对象 ----------------
  collectionList: {
    method: 'GET',
    path: '/api/v1/collections',
    status: 'FROZEN',
    contract: 'ADR-016 / 契约 v2.2',
    note: '集合列表；无 type/kind/category，字段只有编码/名称/版本/成员数/启停'
  } as EndpointDef,
  collectionCreate: {
    method: 'POST',
    path: '/api/v1/collections',
    status: 'FROZEN',
    contract: 'ADR-016 / 契约 v2.2',
    note: '新建集合只收 collection_code + collection_name；编码重复 409'
  } as EndpointDef,
  collectionGet: {
    method: 'GET',
    path: '/api/v1/collections/{id}',
    status: 'FROZEN',
    contract: 'ADR-016 / 契约 v2.2',
    note: '集合详情；返回结构与类型无关'
  } as EndpointDef,
  collectionMembers: {
    method: 'GET',
    path: '/api/v1/collections/{id}/members',
    status: 'FROZEN',
    contract: 'ADR-016 D6 / SDK 3.0',
    note: '带 version 展开成员；服务端按主体可见单元过滤并回 filtered_out_count；空集 ≠ 不过滤'
  } as EndpointDef,
  collectionChangeMembers: {
    method: 'POST',
    path: '/api/v1/collections/{id}/members',
    status: 'FROZEN',
    contract: 'ADR-016 D6 / SDK 3.0',
    note: 'body 只有 add/remove（org_unit_id 数组）；增删同事务生成新版本；结构非法 400 TS-COM-9001'
  } as EndpointDef,

  // ================= 契约 §8：仍未冻结，禁止依赖 =================
  rolePermissionSave: {
    method: 'PUT',
    path: '/api/v1/roles/{id}/permissions',
    status: 'PENDING',
    contract: '§8',
    gapId: 'B-05'
  } as EndpointDef,
  changeList: {
    method: 'GET',
    path: '/api/v1/org-changes',
    status: 'PENDING',
    contract: '§8',
    gapId: 'B-08'
  } as EndpointDef,
  changeDetail: {
    method: 'GET',
    path: '/api/v1/org-changes/{id}',
    status: 'PENDING',
    contract: '§8',
    gapId: 'B-08'
  } as EndpointDef,
  // 已删除：auditLogs / authzDecisionLogs / parties（列表）
  // 后端三个模块均无对应控制器，属前端死代码；保留只会诱导误配代理。
  partyAssignments: {
    method: 'GET',
    path: '/api/v1/parties/{id}/assignments',
    status: 'FROZEN',
    contract: 'V1.0-role-assignment',
    note: '某人的任职列表（分配角色时选 carrier_id）；asOf= 可回看历史时点'
  } as EndpointDef,
  // ---------------- 契约 §8 / B-10：资源目录在线注册（V1.0 已可用） ----------------
  resources: {
    method: 'GET',
    path: '/api/v1/resources',
    status: 'FROZEN',
    contract: 'V1.0-resource',
    note: '分页 page/size，keyword 同时匹配 resource_code / resource_name'
  } as EndpointDef,
  resourceCreate: {
    method: 'POST',
    path: '/api/v1/resources',
    status: 'FROZEN',
    contract: 'V1.0-resource',
    note: '资源 + 动作 + resource:action 权限行同事务生成；编码重复 409 TS-RES-1001'
  } as EndpointDef,
  resourceDetail: {
    method: 'GET',
    path: '/api/v1/resources/{resourceCode}/actions',
    status: 'FROZEN',
    contract: 'V1.0-resource',
    note: '只读动作清单：action_code / action_name / permission_code / enabled'
  } as EndpointDef,
  resourceActionAppend: {
    method: 'POST',
    path: '/api/v1/resources/{resourceCode}/actions',
    status: 'FROZEN',
    contract: 'V1.0-resource',
    note: '给已启用资源追加动作；动作已存在 409'
  } as EndpointDef,
  resourceDisable: {
    method: 'DELETE',
    path: '/api/v1/resources/{resourceCode}',
    status: 'FROZEN',
    contract: 'V1.0-resource',
    note: '软删；仍被角色权限引用时 409 TS-RES-1002，data.role_permission_count 为引用数'
  } as EndpointDef,
  checkBatch: {
    method: 'POST',
    path: '/api/v1/check/batch',
    status: 'PENDING',
    contract: '§8',
    gapId: 'B-07'
  } as EndpointDef,

  // ---------------- 人员档案（V1.0 冻结） ----------------
  personList: {
    method: 'GET',
    path: '/api/v1/persons',
    status: 'FROZEN',
    contract: 'V1.0-person',
    note: '人员档案 + 当前主职；组织调动走变更引擎'
  } as EndpointDef,
  personCreate: {
    method: 'POST',
    path: '/api/v1/persons',
    status: 'FROZEN',
    contract: 'V1.0-person',
    note: '建人员档案，可同时建主职'
  } as EndpointDef,
  personUpdate: {
    method: 'PUT',
    path: '/api/v1/persons/{id}',
    status: 'FROZEN',
    contract: 'V1.0-person',
    note: '只改姓名'
  } as EndpointDef,
  personTransfer: {
    method: 'POST',
    path: '/api/v1/persons/{id}/transfer',
    status: 'FROZEN',
    contract: 'V1.0-person',
    note: '调岗：结束旧主职 + 新建任职（同事务），提交后同步回填 authz 快照'
  } as EndpointDef,
  personOffboard: {
    method: 'POST',
    path: '/api/v1/persons/{id}/offboard',
    status: 'FROZEN',
    contract: 'V1.0-person',
    note: '结束全部当前任职并停用档案'
  } as EndpointDef,

  // ---------------- CSV 导入（V1.0） ----------------
  orgImportPreview: {
    method: 'POST',
    path: '/api/v1/imports/org-units/preview',
    status: 'FROZEN',
    contract: 'V1.0-import',
    note: '组织 CSV dry-run'
  } as EndpointDef,
  orgImportCommit: {
    method: 'POST',
    path: '/api/v1/imports/org-units/commit',
    status: 'FROZEN',
    contract: 'V1.0-import',
    note: '组织 CSV 全量事务提交'
  } as EndpointDef,
  personImportPreview: {
    method: 'POST',
    path: '/api/v1/imports/persons/preview',
    status: 'FROZEN',
    contract: 'V1.0-import',
    note: '人员 CSV dry-run'
  } as EndpointDef,
  personImportCommit: {
    method: 'POST',
    path: '/api/v1/imports/persons/commit',
    status: 'FROZEN',
    contract: 'V1.0-import',
    note: '人员 CSV 全量事务提交'
  } as EndpointDef,
  orgImportBatches: {
    method: 'GET',
    path: '/api/v1/imports/org-units/batches',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '组织导入批次历史'
  } as EndpointDef,
  orgImportRollback: {
    method: 'POST',
    path: '/api/v1/imports/org-units/batches/{id}/rollback',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '组织导入批次回滚'
  } as EndpointDef,
  personImportBatches: {
    method: 'GET',
    path: '/api/v1/imports/persons/batches',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '人员导入批次历史'
  } as EndpointDef,
  personImportRollback: {
    method: 'POST',
    path: '/api/v1/imports/persons/batches/{id}/rollback',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '人员导入批次回滚（离职补偿）'
  } as EndpointDef,
  legalImportPreview: {
    method: 'POST',
    path: '/api/v1/imports/legal-entities/preview',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '法人主体 CSV dry-run'
  } as EndpointDef,
  legalImportCommit: {
    method: 'POST',
    path: '/api/v1/imports/legal-entities/commit',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '法人主体 CSV 提交'
  } as EndpointDef,
  positionImportPreview: {
    method: 'POST',
    path: '/api/v1/imports/positions/preview',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '岗位 CSV dry-run'
  } as EndpointDef,
  positionImportCommit: {
    method: 'POST',
    path: '/api/v1/imports/positions/commit',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '岗位 CSV 提交'
  } as EndpointDef,
  legalEntityList: {
    method: 'GET',
    path: '/api/v1/imports/legal-entities',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '法人主体列表'
  } as EndpointDef,
  positionList: {
    method: 'GET',
    path: '/api/v1/imports/positions',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '岗位列表'
  } as EndpointDef,
  identityLinkList: {
    method: 'GET',
    path: '/api/v1/identity-links',
    status: 'FROZEN',
    contract: 'V1.1-identity',
    note: 'IdP 用户到人员映射列表'
  } as EndpointDef,
  identityLinkCreate: {
    method: 'POST',
    path: '/api/v1/identity-links',
    status: 'FROZEN',
    contract: 'V1.1-identity',
    note: '新增身份映射'
  } as EndpointDef,
  identityLinkUpdate: {
    method: 'PUT',
    path: '/api/v1/identity-links/{id}',
    status: 'FROZEN',
    contract: 'V1.1-identity',
    note: '修改/停用身份映射'
  } as EndpointDef,
  legalImportRollback: {
    method: 'POST',
    path: '/api/v1/imports/legal-entities/batches/{id}/rollback',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '法人主体批次回滚'
  } as EndpointDef,
  positionImportRollback: {
    method: 'POST',
    path: '/api/v1/imports/positions/batches/{id}/rollback',
    status: 'FROZEN',
    contract: 'V1.1-import',
    note: '岗位批次回滚'
  } as EndpointDef,
  permissionHealth: {
    method: 'GET',
    path: '/api/v1/insights/permission-health',
    status: 'FROZEN',
    contract: 'V1.1-insights',
    note: '权限体检报告'
  } as EndpointDef,
  opsMetrics: {
    method: 'GET',
    path: '/api/v1/insights/metrics',
    status: 'FROZEN',
    contract: 'V1.0-ops-metrics',
    note: '运维指标；window=1h|24h|7d。stale_changes 恒为 null 并列入 unavailable_metrics，前端不得补 0'
  } as EndpointDef,
  visibleOrgs: {
    method: 'GET',
    path: '/api/v1/visible-orgs',
    status: 'FROZEN',
    contract: 'V1.1-integration',
    note: '某人在某动作下可见的组织 ID'
  } as EndpointDef,
  denyRuleList: {
    method: 'GET',
    path: '/api/v1/deny-rules',
    status: 'FROZEN',
    contract: 'V1.1-deny',
    note: '显式拒绝规则列表'
  } as EndpointDef,
  denyRuleCreate: {
    method: 'POST',
    path: '/api/v1/deny-rules',
    status: 'FROZEN',
    contract: 'V1.1-deny',
    note: '新增显式拒绝规则'
  } as EndpointDef,
  denyRuleUpdate: {
    method: 'PUT',
    path: '/api/v1/deny-rules/{id}',
    status: 'FROZEN',
    contract: 'V1.1-deny',
    note: '修改/停用显式拒绝规则'
  } as EndpointDef,
  denyRuleDeactivate: {
    method: 'PATCH',
    path: '/api/v1/deny-rules/{id}/deactivate',
    status: 'FROZEN',
    contract: 'V1.1-deny',
    note: '停用显式拒绝规则（软删除，is_active=false，判定立即不再命中）'
  } as EndpointDef
} as const

export type ApiKey = keyof typeof API

const warned = new Set<ApiKey>()

/** 调用未冻结契约时在开发环境警告一次（不阻断，便于尽早暴露"偷偷依赖"） */
export function touchEndpoint(key: ApiKey): EndpointDef {
  const def = API[key]
  if (def.status === 'PENDING' && import.meta.env.DEV && !warned.has(key)) {
    warned.add(key)
    // eslint-disable-next-line no-console
    console.warn(
      `[契约缺口] ${key} → ${def.method} ${def.path} 属于契约 ${def.contract} 未冻结项（${def.gapId ?? '-'}），禁止依赖其字段`
    )
  }
  return def
}

/** '/api/v1/org-units/{id}' + { id: 'OU-1' } → '/api/v1/org-units/OU-1' */
export function fillPath(template: string, params: Record<string, string> = {}): string {
  return template.replace(/\{(\w+)\}/g, (_, k: string) => encodeURIComponent(params[k] ?? ''))
}
