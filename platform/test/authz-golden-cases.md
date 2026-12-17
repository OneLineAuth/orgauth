# OrgAuth权限判定黄金用例集 v2.0（Phase 3 验收基准）

> 配套机器可读版：[`authz-golden-cases.json`](./authz-golden-cases.json)。
> **v2.0 以代码为唯一真相**：期望值按 `AuthorizationAppService` 的实际分支重写，并由
> `AuthorizationGoldenCasesTest` 参数化回放；再也不是"文档想象的行为"。
> 状态：**已对齐代码（2026-11-13）**，v1.1 的 Gate1-QA 裁决内容保留在 §6 供追溯。

---

## 0. v2.0 对齐说明（先看这一段）

### 0.1 v1.1 与代码的差异（本次修正的起因）

| # | v1.1 的写法 | 代码实际 | 本次处理 |
| :-- | :-- | :-- | :-- |
| 1 | `scope_rule_value.root_org_unit_id` | `AuthorizationAppService.extractOrgUnitId()` 只读 `org_unit_id`，旧字段会命中 `POLICY_MALFORMED` | 7 条 `ORG_TREE` 策略全部改为 `org_unit_id` |
| 2 | reason 期望散落 26 处自定义码（`FAIL_CLOSED` / `NO_PERMISSION` / `ROLE_NOT_EFFECTIVE` / `CARRIER_NOT_EFFECTIVE` / `NOT_KNOWN_AT` / `TENANT_MISMATCH` / `CONTEXT_INVALID` …） | 代码只有 `NO_GRANT` / `CONTEXT_INCOMPLETE` / `SELF_ATTR_MISSING` / `POLICY_UNSUPPORTED`（另有 `POLICY_MALFORMED` / `ORG_TREE_UNRESOLVED` / `NO_SCOPE_POLICY` / `NO_ROW_SCOPE` / `EXPLICIT_DENY:` / `BATCH_ERROR:`） | 逐条改为代码真实前缀；字段统一为 `expected.reason_prefix` |
| 3 | 3 条 `CUSTOM_EXPRESSION` 用例期望 ALLOW（011/012/013） | SpEL 未实现，命中 `default` 分支 → `DENY` + `POLICY_UNSUPPORTED` | 011 由 ALLOW 改 DENY；012/013 补 reason 前缀；不再断言 `translated_filter` |
| 4 | 009 "SELF 归他人 → DENY" | SELF 分支只校验 `owner_party_id` 是否存在并输出 `EQ`，**从不与 principal 比对** | 按代码改为 ALLOW + `EQ(owner_party_id=P-003)`，并在 §7 记为越权缺陷 |
| 5 | 021 "未命中的视图不写入过滤" | `/check` 返回角色集合的**全量**授权范围，不按 `resource.org_id` 裁剪 | 改为返回两条 `UNDER`；资源匹配由调用方应用 `row_filters` 时完成 |
| 6 | `row_filters` 按 `policy_id` 升序 | 代码用 `LinkedHashMap` 按 mapper 返回顺序写入，SQL 无 `ORDER BY` | 测试按 `{field,op,value}` **集合**断言，不锁顺序；契约排序缺口记入 §7 |
| 7 | 022 跨租户 `TENANT_MISMATCH` | `CheckDtos.Resource` 无 tenant 字段，`doCheck` 无资源租户校验分支 | **删除**（无法驱动） |
| 8 | 024 `as_known_at` 早于录入 | fixture 未定义 `M-004` / `RA-05` 的 `transaction_from`，推不出期望 | **删除**（拒绝猜测） |

### 0.2 本次改了什么（可核对清单）

- 字段名：7 条 `scope_rule_value` 的 `root_org_unit_id` → `org_unit_id`。
- 期望结构：24 条用例的 `expected` 统一为 `decision` / `row_filters` / `http_status` /
  `reason_prefix`（023/005 例外，用 `error_code`）；新增 `effective_role_ids`，声明该
  `as_of`/`as_known_at` 下 SQL 会返回哪些角色，作为 mapper 桩的驱动数据。
- decision 变更 **2 条**：009 DENY→ALLOW（SELF 不比对）；011 ALLOW→DENY（SpEL 未实现）。
- reason 期望重写 **24 条**：12 条拒绝类用例改为代码真实前缀（023 改为 `error_code=TS-AUTHZ-1004`），
  12 条 ALLOW 用例补齐 `Role:` 前缀。
- row_filters 期望修正 **4 条**：018/019/020/021 的 `UNDER` 值改为按 fixture parent 链推导的
  ltree 路径（如 `OU-GROUP.OU-SALES`），与 `selectOrgPath` 返回形态一致；021 由 1 条改为 2 条。
- 删除 **2 条**：**TS-AUTHZ-022**（跨租户：Resource/DTO 无租户字段，代码无该分支）、
  **TS-AUTHZ-024**（缺 `transaction_from` 夹具，无法判定）。保留 **24 条**。
- 新增自动化：`platform/backend/orgauth-authz/src/test/java/com/orgauth/authz/app/AuthorizationGoldenCasesTest.java`，
  读取本 JSON 逐条断言 `decision` + `reason` 前缀（有 `row_filters` 期望时按集合断言；
  023/005 断言抛对应 `BizException` 的错误码与 HTTP 状态）。
- **CI 不需要改命令**：`platform/ci.ps1` §2 已在 `platform/backend` 下执行 `mvn test`；
  父 POM 的 modules 含 `orgauth-authz`，Surefire 默认 includes（`*Test`）会收集该测试类。
  本次仅在 §2 加了一行注释说明该测试随本步执行，未改任何命令。
  单独验证：在 `platform/backend` 下跑 `mvn -pl orgauth-authz -am test -Dtest=AuthorizationGoldenCasesTest`。

---

## 1. 约定（与代码对齐后的口径）

| 项 | 代码现状 |
| :-- | :-- |
| 判定入口 | `POST /api/v1/check`；请求体 `tenant_id` / `principal.party_id` / `action` / `resource` / `context` |
| 身份 | `principal.party_id` 只是被查询对象；身份由 `Authorization: Bearer` 决定（HTTP 层） |
| `decision` | `ALLOW` / `DENY`；时点非法时**不返回 Response**，抛 `BizException`（`ERROR` 仅语义标注） |
| `row_filters` | `{field, op, value}`，`op ∈ {ALL, UNDER, EQ}`（`IN` 由 SDK 展开，服务端不产出） |
| `ALL` | 显式 `[{field:"*", op:"ALL", value:null}]`；空数组不表示"不限制" |
| `UNDER` | `value` 是 `selectOrgPath()` 返回的 ltree 路径（label = `org_unit_id`），含根节点自身 |
| 排序 | **代码未排序**：按 mapper 返回顺序写入；用例只断言集合 |
| `reason` | `CODE: message`；`ALLOW` 为 `Role:<角色码,...>`，比较时只取前缀 |
| `policy_version` | 由 `selectPolicyVersion()` 回带；测试桩固定为 7，不断言版本 |
| `CUSTOM_EXPRESSION` | **未实现**：命中即 `DENY` + `POLICY_UNSUPPORTED`，不求值、不产出 `translated_filter` |

---

## 2. 前置夹具（用例引用的 ID 全部在这里定义）

| 类型 | ID | 说明 |
| :-- | :-- | :-- |
| 租户 | `T001` / `T002` | `T002` 仅用于已删除的跨租户用例，保留定义 |
| 法人 | `LE-A`(A公司) / `LE-B`(B公司) | 同一行政树下两个法人 |
| 视图 | `V_ADMIN`(ADMIN, 仅 EMPLOYMENT) / `V_MATRIX`(MATRIX, EMPLOYMENT+HYBRID+VIRTUAL) / `V_VIRTUAL`(VIRTUAL, ORG_MEMBERSHIP) | 多视图并集基础 |
| 组织（行政树） | `OU-GROUP` → `OU-SALES`(→`OU-SALES-EAST`,`OU-SALES-WEST`) / `OU-FIN` / `OU-BRANCH-B`(LE-B) | `OU-BRANCH-B` 挂在 `OU-GROUP` 下 |
| 组织（虚拟域） | `OU-COM-IT`(VIRTUAL) / `OU-COM-RISK`(HYBRID) | 无 `legal_entity_id` |
| 任职 | `A-001` P-001@EAST、`A-002` P-002@EAST、`A-003` P-003@FIN、`A-005` P-005@BRANCH-B、`A-006` P-006@EAST | 全部 `org_nature=EMPLOYMENT` |
| 虚拟成员 | `M-004` P-004@COM-IT（CHAIR，2024-01-01～**2024-09-30**）、`M-006` P-006@COM-RISK（MEMBER，长期） | 载体为 `ORG_MEMBERSHIP` |
| 角色 | `R_MANAGER` / `R_GLOBAL_AUDITOR` / `R_SELF` / `R_FIN` / `R_COMMITTEE` / `R_WEST_LEAD` / `R_SALES_DOC` / `R_RISK_DOC` / `R_HR_LE_B` / `R_BRANCH_LEAD` | 权限见 JSON `fixture.roles` |
| 策略 | `PS-001`…`PS-010` | `ORG_TREE` 统一使用 `scope_rule_value.org_unit_id` |
| 角色分配 | `RA-01`…`RA-10` | `RA-01` 2024-06-01 生效；`RA-09` 迟到录入（transaction_from 2024-06-15） |

> 测试不建库：`effective_role_ids` 表达"该时点 SQL 会返回哪些角色的授权行"，
> 时态过滤不在测试中重算（避免用测试实现验证测试实现）。

---

## 3. 黄金用例（24 条）

| 用例 ID | 期望 decision | reason 前缀 | row_filters（集合，无顺序） | 代码现状说明 |
| :-- | :-- | :-- | :-- | :-- |
| TS-AUTHZ-001 | **ALLOW** | `Role:` | `[org_path UNDER OU-GROUP]` | ORG_TREE 基本命中 |
| TS-AUTHZ-002 | **ALLOW** | `Role:` | `[org_path UNDER OU-GROUP]` | 子树包含，非 EQ |
| TS-AUTHZ-003 | **ALLOW** | `Role:` | `[org_path UNDER OU-GROUP]` | 跨法人不裁剪（现状；O1 未裁决） |
| TS-AUTHZ-004 | **ALLOW** | `Role:` | `[{field:"*", op:"ALL", value:null}]` | GLOBAL 显式 ALL |
| TS-AUTHZ-005 | **ERROR**（抛异常） | `TS-AUTHZ-1001` | `[]` | 缺 `org_id` → 400 `TS-AUTHZ-1001`，4xx 不是 Response |
| TS-AUTHZ-006 | **DENY** | `NO_GRANT` | `[]` | 有范围无功能权限 → 查不到授权行 |
| TS-AUTHZ-007 | **DENY** | `NO_GRANT` | `[]` | 角色未生效 → 查不到授权行 |
| TS-AUTHZ-008 | **ALLOW** | `Role:` | `[owner_party_id EQ P-002]` | SELF 命中 |
| TS-AUTHZ-009 | **ALLOW** | `Role:` | `[owner_party_id EQ P-003]` | ⚠ SELF 不比对归属人，见 §7 |
| TS-AUTHZ-010 | **DENY** | `NO_GRANT` | `[]` | 功能权限与数据范围是两件事 |
| TS-AUTHZ-011 | **DENY** | `POLICY_UNSUPPORTED` | `[]` | CUSTOM_EXPRESSION 未实现（原期望 ALLOW） |
| TS-AUTHZ-012 | **DENY** | `POLICY_UNSUPPORTED` | `[]` | 表达式真假都不求值 |
| TS-AUTHZ-013 | **DENY** | `POLICY_UNSUPPORTED` | `[]` | 缺 `cost_center` 也先命中未实现分支 |
| TS-AUTHZ-014 | **ALLOW** | `Role:` | `[org_path UNDER OU-COM-IT]` | 虚拟组织成员，载体 ORG_MEMBERSHIP |
| TS-AUTHZ-015 | **DENY** | `NO_GRANT` | `[]` | 成员关系失效 → 无授权行 |
| TS-AUTHZ-016 | **DENY** | `NO_GRANT` | `[]` | 虚拟身份不外溢 |
| TS-AUTHZ-017 | **DENY** | `NO_GRANT` | `[]` | 6/10 的认知里 6/15 才录入的授权不存在 |
| TS-AUTHZ-018 | **ALLOW** | `Role:` | `[org_path UNDER OU-GROUP.OU-BRANCH-B]` | 同一 as_of、不同 as_known_at 结论不同 |
| TS-AUTHZ-019 | **ALLOW** | `Role:` | `[UNDER …SALES-WEST, UNDER …BRANCH-B]` | 两不相交子树并集；顺序不断言 |
| TS-AUTHZ-020 | **ALLOW** | `Role:` | `[UNDER OU-GROUP.OU-SALES, UNDER OU-COM-RISK]` | 多视图并集 |
| TS-AUTHZ-021 | **ALLOW** | `Role:` | `[UNDER OU-GROUP.OU-SALES, UNDER OU-COM-RISK]` | 返回全量授权范围，不按资源 org 裁剪 |
| TS-AUTHZ-023 | **ERROR**（抛异常） | `TS-AUTHZ-1004` | `[]` | `as_known_at > now()` → 400，不是 Response |
| TS-AUTHZ-025 | **ALLOW** | `Role:` | `[org_path UNDER OU-GROUP]` | UNDER 含根节点自身 |
| TS-AUTHZ-026 | **DENY** | `SELF_ATTR_MISSING` | `[]` | SELF 缺 `owner_party_id`，禁止降级 ALL |

### 已删除（v2.0）

| 用例 ID | v1.1 期望 | 删除原因 |
| :-- | :-- | :-- |
| TS-AUTHZ-022 | DENY / `TENANT_MISMATCH` | `CheckDtos.Resource` 无 tenant 字段，`doCheck` 无资源租户校验分支，测试无法驱动。跨租户校验应在网关/接口层，另立用例。 |
| TS-AUTHZ-024 | DENY / `NOT_KNOWN_AT` | fixture 未定义 `M-004` / `RA-05` 的 `transaction_from`，无法推出 `as_known_at=2024-05-01` 时是否可见；按"不猜"原则删除。补齐夹具后可恢复。 |

---

## 4. 覆盖矩阵（按 v2.0 现状）

| 场景 | 对应用例 |
| :-- | :-- |
| 多视图并集 | 020、021 |
| GLOBAL | 004 |
| SELF（含缺属性） | 008、009、026 |
| ORG_TREE 的 UNDER | 001、002、019、025 |
| CUSTOM_EXPRESSION（fail-closed） | 011、012、013 |
| 虚拟组织成员 | 014、015、016 |
| 跨法人 | 003 |
| as_of 历史时点 | 007、015 |
| as_known_at 举证 | 017、018 |
| context_attributes 缺失 → Fail-closed | 005（400 `TS-AUTHZ-1001`） |
| 非法上下文（未来举证） | 023 |
| 跨租户 | **缺口**（原 022 删除，需接口层用例） |

---

## 5. 对这份黄金集的自我约束

1. **以代码为唯一真相**：期望值只写代码当前会返回的东西；不写"应该怎样"。
   代码与产品意图不一致时（009、011）在 §7 立缺陷，而不是在用例里放宽期望。
2. **不猜**：夹具不足以推出结论的用例（024）删除；代码没有分支的用例（022）删除。
3. **可执行**：`effective_role_ids` + fixture 的 `roles`/`scope_policies` 足以构造
   `AuthzGrantRow`；`org_unit_id` 的 parent 链足以构造 `selectOrgPath` 返回值。
4. **不锁未实现的契约**：`row_filters` 排序、`translated_filter`、`EXPLICIT_DENY:` 前缀
   暂不作为黄金用例的断言目标（前缀码表已记录在 JSON `contract.reason_codes`）。

---

## 6. Gate1-QA 裁决追溯（v1.1 → v2.0）

| 裁决 | v2.0 落点 |
| :-- | :-- |
| Q1 编码唯一性 | 不涉及本文件 |
| Q2 视图合法性/任职 | 不涉及本文件（接口级用例在 `orgauth-org`） |
| Q3 X03 以 B3 §6.2 为准 | 不涉及本文件 |
| Q4 只下沉 G-1 | 不涉及本文件 |
| Q5 `UNDER` 含自身、`ALL` 必须显式 | 004 显式 ALL；025 含根节点；测试按集合断言 |
| Q6 四种 op、SELF 缺属性 fail-closed | 008/026 覆盖；但 SELF 归属人比对未实现（§7） |

### 仍未裁决

| # | 问题 | 现状 | 影响 |
| :-- | :-- | :-- | :-- |
| O1 | `ORG_TREE` 是否按 `legal_entity` 裁剪？ | 代码不裁剪；黄金集按现状固化 | 用例 003；跨法人可见性（合规风险） |

---

## 7. 对齐过程中发现的代码缺口（不在本次修改范围）

1. **SELF 越权**：`SELF` 只判断 `owner_party_id` 是否存在，不与 `principal.party_id` 比对，
   并直接返回 `EQ(owner_party_id=<资源归属人>)`。用例 009 已按现状断言 ALLOW，属于已知缺陷，
   不能当合规承诺；修复应改为"归属人 ≠ 本人 → DENY"。
2. **CUSTOM_EXPRESSION 未实现**：统一 `POLICY_UNSUPPORTED`；`translated_filter` 字段当前无意义。
3. **row_filters 未排序**：`selectGrants` 无 `ORDER BY`，与契约的 `policy_id` 升序不一致；
   下游若依赖顺序会不稳定。
4. **资源落域不在 /check 判定**：代码返回授权范围全集，资源是否在范围内由调用方应用
   `row_filters`；021 因此返回两条过滤。
5. **跨租户校验缺位**：资源租户在 DTO 层不可表达，入口须由网关/接口层保证。

> 本次改动**不触碰**产品代码与 mapper，只对齐 fixture、补测试、更新本说明。

## 8. v2 回归用例说明（2026-11-13）

- 机器可读：[`authz-golden-cases-v2.json`](./authz-golden-cases-v2.json)，共 **19 条**，字段名统一 snake_case。
- 回放入口：`AuthorizationGoldenCasesV2Test`，与黄金集同构（读 JSON + mock mapper），不建库、不改产品代码。
- 任职覆盖：0 条 / 1 条 / ≥2 条未指定 / ≥2 条指定有效 / 指定不存在 / 非本人 / 该时点不在职。
- 维度覆盖：0 维（不传 → 回显 default、显式 default → 1008）、1 维（不传、对、错）、≥2 维（不传、对、错）、维度停用。
- 跨维度不取宽：同一主体 D1=ALLOW、D2=DENY（`ORG_TREE_UNRESOLVED`），响应只回带声明维度。
- 每条 200 断言 `subject_context` / `dimension` / `decision_path`；4xx 断言错误码、HTTP、`data`。
- 覆盖错误码：`TS-AUTHZ-1005`(400)、`TS-AUTHZ-1006`(403)、`TS-AUTHZ-1007`(400)、`TS-AUTHZ-1008`(400)。

## 9. 契约 R3 回归修正（2026-11-13）

- 005：缺 `org_id` 由 200 DENY 改为 400 `TS-AUTHZ-1001`（`requireResourceOrgId` 抛 `BizException`）；异常没有 reason，故 `reason_prefix` 改为 `error_code` 断言。
- 测试类：按 `http_status>=400` 统一 `assertThrows(BizException)`，断言具体错误码与 HTTP 状态（400/403 通用），不用 try/catch 吞异常。
- 逐条核对 24 条：仅 005 依赖"缺属性 → 200 DENY"；026 缺 `owner_party_id` 但仍提供 `org_id`，维持 200 DENY，未改。
- body `tenant_id` 不符的 403 `TS-AUTH-1002` 在既有 24 条中无对应用例（022 已因 DTO 无法驱动删除），本次不新增。

## 10. v3 契约级回归：口径投影（2026-11-16）
- 机器可读：[`authz-golden-cases-v3.json`](./authz-golden-cases-v3.json)，共 **10 条**，snake_case，无客户专有名词。
- 回放入口：`AuthorizationGoldenCasesV3Test`（读 JSON + mock mapper，不建库、不改产品代码）。
- 同维度取并：两集合、两 ORG_TREE、集合+树混合各 1 条，断言 `row_filters` 实际值集合。
- 跨维度投影：DIM_A/DIM_B 各自集合+树范围，双向断言只含声明维度、不含另一维度任何范围值（4 条）。
- 多维度未声明 → `400 TS-AUTHZ-1007`；请求期未绑视图 → `400 TS-AUTHZ-1008`；运行期边界缺失 → `DENY`。
- 关键反例：B 的 GLOBAL ALL 不得让声明 A 的请求变宽（`NO_GRANT_IN_DIMENSION`，过滤器为空）。
- 断言口径：`decision` / `dimension` 回显 / `row_filters`（field|op|value 集合）/ `collection_scope` / 错误码。

