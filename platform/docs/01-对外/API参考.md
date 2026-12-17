# 授权判定接口：/check 单次与批量权限校验 API

> 版本：v1.0 ｜ 更新日期：2026-11-20 ｜ 状态：已发布

授权判定接口是业务系统向底座提问的唯一入口：一次 `POST /api/v1/check`，回答"这个人能不能做这件事、能看哪些行、凭什么"。这篇权限校验 API 文档给客户开发与 ISV 一份可照抄的契约，含字段、响应与错误码。

## 这篇讲什么（三行）

- 适合谁看：客户方后端开发、ISV 与集成商的接口开发人员
- 读完能做什么：用一条 curl 拿到第一次 ALLOW 或 DENY，并按错误码自己修好 400
- 预计耗时：15 分钟

## 两个端点，一套字段

单次判定用 `POST /api/v1/check`；列表页、批量校验用 `POST /api/v1/check/batch`，请求体是 `{"requests":[ ... ]}`，每一项与单次请求完全同形。

批量的两条硬规则：

- 单批最多 100 条，整批共用同一时点，`context` 请整批保持一致。
- 任一条是请求缺陷（缺 `org_id`、任职不唯一、维度未声明、时点非法），**整批 400**，不会给你半批结论；单条内部异常才降级为该项 `DENY`，`reason` 以 `BATCH_ERROR:` 开头。

## 字段一律 snake_case，未知字段直接 400

这是踩过的坑，也是安全设计：字段名拼错时**不会静默忽略、不会悄悄换一个时点或主体**，而是当场拒绝。把 `context.as_of` 写成 `context.asOf`，请求返回 400，`message` 会指出未知字段，并列出**该层级**的可用字段；`data.unknown_fields` 是机器可读清单。批量请求的错误路径带下标，如 `requests[0].context.asOf`。

| 层级 | 字段 | 必填 | 说明 |
|:--|:--|:--:|:--|
| 根 | `subject` | ✅ | 判定主体 |
| 根 | `action` | ✅ | `<资源类型>:<动作>`，如 `purchase:read`，需先在底座登记 |
| 根 | `resource` | ✅ | 资源引用 |
| 根 | `context` | ✖ | 时点与授权维度；不传 = 当前时点 + 租户默认维度 |
| `subject` | `party_id` | ✅ | 被判定的人 |
| `subject` | `acting_assignment_id` | ✖ | 以哪条任职判定；0 条或 ≥2 条时必填，否则 400 |
| `resource` | `type` / `id` | ✅ | 资源类型与实例 ID，用于留痕与举证 |
| `resource` | `context_attributes` | ✅ | 业务属性，至少含 `org_id`；内部键由你方自定义，不参与未知字段校验 |
| `context` | `as_of` | ✖ | 业务时点；不传 = 当前 |
| `context` | `as_known_at` | ✖ | 认知时点；只能与 `as_of` 同时出现 |
| `context` | `dimension` | ✖ | 授权口径；多维度租户必须显式选一个 |

`tenant_id` 不要放在请求体里：租户只从令牌或 `X-Tenant-Id` 解析，两者不一致会被 403 拒绝。

## 响应怎么读

| 字段 | 取值 | 怎么用 |
|:--|:--|:--|
| `decision` | `ALLOW` / `DENY` | 能不能做。DENY 时 `row_filters` 恒为空数组 |
| `reason` | 可读原因 | 排障唯一入口。ALLOW 形如 `Role:PLANT_MANAGER;Sources:POSITION`；DENY 前缀有 `ISOLATION_CROSS_UNIT:`、`NO_GRANT_IN_DIMENSION:` 等 |
| `row_filters` | 数组 | 能看哪些行；`UNDER` / `ISOLATION` / `COLLECTION` 要调对应展开接口，别自己切路径 |
| `field_policy` | 对象 | 字段级策略：`mode` 恒为 `EXPLICIT`，`uncovered` 恒为 `HIDDEN`；只给策略，不返回脱敏后的数据 |
| `policy_version` | 字符串 | 本次判定读到的策略版本，与 `current_policy_version` 对账用 |
| `decision_path` | `FAST` / `TEMPORAL` | 只表示请求有没有带时点参数，不代表耗时，也不是性能分档 |
| `subject_context` | 对象 | 以哪条任职判的：`assignment_id`、`position_id`、`org_unit_id` |

行过滤的 `op` 只有六种：`ALL`（不限制，`field` 为 `*`）、`EQ`（精确等于）、`IN`（值在集合内）、`UNDER`（组织子树）、`ISOLATION`（隔离单元，值是该单元 ID）、`COLLECTION`（集合，值形如 `COL-1@3`，必须带版本）。空数组不等于"不限制"，不限制必须由 `ALL` 显式表达——这个歧义在别处导致过整表放行。

行过滤加字段策略，就是这个细粒度权限接口和普通角色接口的区别：角色接口只回一个布尔值，这里回的是可以直接拼进 SQL 的可见范围。

## 时间语义与多任职：两条不能让步的规则

`as_of` 是**当时的事实**，`as_known_at` 是**当时记录到的内容**。两个都不传 = 看当前；传了 `as_of`（可再带 `as_known_at`）= 按你指定的时点回放。只传 `as_known_at` 是非法组合，直接 400。

多任职必须显式指定任职：同一时点有 0 条或 ≥2 条有效任职、又没传 `subject.acting_assignment_id`，返回 400。**系统不取并集，也不回落主职**——并集等于放大权限，回落主职等于替客户猜。响应 `data.candidate_assignment_ids[]` 给出候选，选一条重试即可。

## 一段可直接复制的 curl

```bash
curl -sS -X POST "https://orgauth.cn/api/v1/check" \
  -H "Content-Type: application/json" \
  -H "X-Tenant-Id: T-ACME" \
  -H "Authorization: Bearer $ORGAUTH_ADMIN_TOKEN" \
  -H "X-Act-As: P-ZHANGWEI" \
  -d '{
    "subject": {"party_id": "P-ZHANGWEI", "acting_assignment_id": "ASG-ZW-PLANTA-MANAGER"},
    "action": "purchase:read",
    "resource": {"type": "purchase", "id": "PO-2026-0001",
                 "context_attributes": {"org_id": "OU-PLANT-A"}},
    "context": {"as_of": "2025-02-10T00:00:00Z",
                "as_known_at": "2026-11-19T00:00:00Z",
                "dimension": "ORG"}
  }'
```

## 调用约定：租户头、管理员令牌与 API Key

- `X-Tenant-Id`：每个请求都带，标明在哪个租户里判定。业务系统不要从前端传，由后端配置注入。
- `Authorization: Bearer <管理员令牌>`：管理端与沙箱使用，权限大，**不得下发到浏览器或业务前端**。`X-Act-As` 只允许管理员角色使用，用于"以某人身份查看"，会留审计。
- `X-API-Key`：业务系统对接用服务级 Key，只放后端；它没有管理权限，也不配合 `X-Act-As` 使用。两种身份选一种，不要混发。
- 超时、5xx、断连一律按拒绝处理，不要读本地缓存放行；`429` 是限流，按指数退避重试，不要当成 `DENY`。
- 业务系统不得直连底座数据库，判定只能走这个接口。

## 常见错误码

| 码 | HTTP | 含义 | 修法 |
|:--|:--:|:--|:--|
| `TS-AUTHZ-1001` | 400 | 缺 `subject.party_id` 或 `context_attributes.org_id`，或 `subject` 与旧字段并存 | 按 `data.missing_fields[]` 补齐 |
| `TS-COM-9001` | 400 | 未知字段，或类型/格式不合法 | 按提示改字段名；`data.unknown_fields` 给出清单 |
| `TS-AUTHZ-1005` | 400 | 任职不唯一（0 条或 ≥2 条） | 从 `candidate_assignment_ids[]` 选一条填 `acting_assignment_id` |
| `TS-AUTHZ-1006` | 403 | 显式指定的任职不存在、不属于本人或该时点不在职 | 核对任职 ID 与时点 |
| `TS-AUTHZ-1003` | 400 | 只传 `as_known_at` 而没传 `as_of` | 补上 `as_of`，或两个都不传 |
| `TS-AUTHZ-1007` | 400 | 多维度租户未传 `context.dimension` | 从 `data.enabled_dimensions[]` 选一个 |
| `TS-COM-9017` | 503 | 数据库或依赖暂不可用 | 稍后重试；调用方保持 fail-closed |

跨隔离单元的 `DENY` 不在上表：它是**正常结论**，HTTP 200，`reason` 以 `ISOLATION_CROSS_UNIT:` 开头，不该当异常告警。

## 常见问题

### Q1：为什么字段用下划线，写成驼峰就报错？

**A：** 因为驼峰会被当成另一个字段。曾经 `asOf` 被静默忽略，`as_of` 落到"今天"，同一请求得到不同结论。现在未知字段一律 400，拼错不会改变判定。

### Q2：一个人兼两个岗，能不能自动取权限大的那个？

**A：** 不能。系统要求你显式传 `acting_assignment_id`，按那一条任职判定；不传且候选不唯一时返回 400。取并集等于放大权限，我们不这么做。

### Q3：跨隔离单元为什么是 DENY，而不是 403？

**A：** 403 表示请求本身有问题；跨单元是"这次判定不允许"，属于正常业务结论，所以返回 200 + DENY，并在 `reason` 里写清原因，方便业务侧提示和审计。

### Q4：不传 `as_of` 和传今天，结果一样吗？

**A：** 通常一样，但路径不同。不传走 `FAST` 读当前快照；传了（哪怕就是今天）走 `TEMPORAL` 按时点回源。需要可复现的举证时，建议显式传时点。

### Q5：接口返回 ALLOW，为什么列表还是查不到数据？

**A：** ALLOW 只说明动作被授权，能看到哪些行由 `row_filters` 决定。把这些条件拼进你的查询，或用 SDK 展开后拼 `org_id IN (...)`；只判断 decision 而不处理行过滤，等于绕过了数据范围。

### Q6：判定接口性能怎么样，能扛住列表页吗？

**A：** 列表页请用 `/check/batch`，不要循环单条。开发库单机实测约 4,800 次/秒（32 并发、P95 19ms），**这是参考值，不是承诺**，实际以你的组织规模、网络和部署规格为准。

## 相关文档

- 接入指南：30 分钟
- 功能清单
- 给 ISV 的一页纸
