# OrgAuth后端工程骨架（platform/backend）

> 状态：**结构基线，可直接进入开发。本代码仍未经编译验证**（本会话无可用 shell：`Remove-Item`/`mvn` 均被沙箱拒绝）。

## 0. 铁律：DDL 单一来源

**本项目 DDL 唯一来源 = `platform/sql`。任何模块不得自带 Flyway 迁移脚本。**

- 服务侧只读 `classpath:db/platform`，内容由父 POM 的 `maven-resources-plugin`（execution `copy-platform-sql`）
  从 `platform/sql` 按**显式清单**拷入：`V1__bootstrap → V2__core → V3__org → V4__assign → V5__authz
  → V6__integration → V7__rls → V8__seed`。
- 显式清单而非 `**` 递归：`platform/sql` 下仍存在历史遗留的 `V0__extensions.sql`、`org/V1__org.sql`、
  `V2__rls.sql`、`V3__seed.sql`（schema 为 `org`/`core`，已被 V1-V8 取代）。递归打包会让 Flyway 看到
  两个 `V1`，直接报 `Found more than one migration with version 1`。
- 新增 DDL → 在 `platform/sql` 加 `V9__xxx.sql`，**并同步修改父 POM 的 includes 清单**（清单即闸门）。
  漏改的表现是"迁移文件存在、jar 里没有"，本地跑 `mvn` 一切正常、部署到新环境才少表 —— 属于静默失败。
  CI 必须加一条检查：**清单条数 == `platform/sql/V*.sql` 实际条数**，脚本见
  `platform/backend/scripts/check-sql-manifest.sh`（当前会报 3 个 legacy 文件，旧脚本删除后转绿）。
- 本地/生产迁移：
  ```bash
  # 方式 A（推荐生产）：独立迁移任务执行，服务只连库
  ORGAUTH_FLYWAY_LOCATIONS=filesystem:../sql FLYWAY_ENABLED=false
  # 方式 B（本地开发）：让 org 服务启动时自动跑 V1-V8（幂等，但需要跨 schema 权限）
  FLYWAY_ENABLED=true mvn -pl orgauth-org spring-boot:run
  ```
  默认 `classpath:db/platform`，可用 `ORGAUTH_FLYWAY_LOCATIONS` 覆盖为 `filesystem:../sql`（仅当上面那批
  旧脚本被删除后，否则会命中重复版本号）。

> ⚠ 待执行（本会话无 shell，无法物理删除）：以下 3 个文件已清空为注释空壳、且不在任何 Flyway location 中，
> 请手工删除以免后人误改：
> ```
> platform/backend/orgauth-org/src/main/resources/db/migration/V1__init_org_unit.sql
> platform/backend/orgauth-org/src/main/resources/db/migration/V2__init_outbox.sql
> platform/backend/orgauth-core/src/main/resources/db/migration/V1__init_core_placeholder.sql
> ```

## 1. 构建与启动

```bash
cd platform/backend
mvn -q clean verify                    # 编译 + 单测 + ArchUnit A1-A10
mvn -pl orgauth-archtest test          # 只跑架构守护（最快门禁）
FLYWAY_ENABLED=true mvn -pl orgauth-org spring-boot:run     # 默认 18081（可用 ORGAUTH_ORG_PORT 覆盖）
```

启动前置：JDK 21、Maven 3.9+、PostgreSQL 14+。库/角色见 `platform/sql/README.md`；
`org_unit` 有外键指向 `orgauth_core.tenant`，所以**必须先跑 V2__core 再跑 V3__org**（V1-V8 已按此排序）。

调用示例（契约 §0.2：租户来自 token，本地用 `X-Tenant-Id` 模拟）：

```bash
curl -X POST http://localhost:18081/api/v1/org-units \
  -H 'Content-Type: application/json' -H 'X-Tenant-Id: T001' \
  -d '{"org_code":"OU-A","org_name":"研发一部","org_nature":"EMPLOYMENT",
       "parent_id":null,"view_code":"ADMIN","effect_date":"2024-06-01"}'

curl 'http://localhost:18081/api/v1/org-units/{id}'                    -H 'X-Tenant-Id: T001'
curl 'http://localhost:18081/api/v1/org-units/{id}?as_of=2024-06-15'   -H 'X-Tenant-Id: T001'
curl -X PUT http://localhost:18081/api/v1/org-units/{id} -H 'X-Tenant-Id: T001' \
  -H 'Content-Type: application/json' -d '{"org_name":"研发一部（新）","ext":{}}'
```

## 2. 模块职责

| 模块 | 职责 | 现状 |
| :-- | :-- | :-- |
| `orgauth-common` | 响应信封 / 错误码 / 异常 / 租户上下文 / ID / 时钟 + **双时态写入内核** + RLS 切面 | 内核完整 |
| `orgauth-contract` | 服务间 DTO 与事件（纯数据），已按 P0 契约对齐 | org/change/auth/authz 四组 |
| `orgauth-core` | 模块化单体：party / tenant / extend / govern + `spi` 唯一跨域入口 | 仅骨架 |
| `orgauth-org` | 组织域，**完整纵切样板** | org_unit 可跑通 |
| `orgauth-assign` | 任职 / 虚拟成员 / 汇报关系 | 仅分层骨架 |
| `orgauth-authz` | 鉴权 / 资源目录 / 决策日志 | 仅分层骨架 |
| `orgauth-archtest` | ArchUnit A1-A8 + 追加 A9/A10 | 可执行 |
| `orgauth-test` | 内存时态仓储 / 可拨时钟 / 真 PG 基类 / 内核测试 | 可用 |

## 3. 时态内核（common.temporal）

```
TemporalEntity               双时态四字段 + 版本号 + 状态
TemporalRepository<T>        findCurrent / findAsOf / insert / closeAndInsert / close（无 update、无 delete）
AbstractTemporalRepository   写入顺序模板（校验 → 闭合 → 插入），换 ORM 只换子类
TemporalSqlBuilder           三场景谓词（当前态 / as_of / as_of+as_known_at）
TemporalWriteGuard           列不可变校验（按 yml 的 immutable/system-only 列配置）
```

**三个关键设计决策**

1. **区分"业务时间切分"与"认识时间纠正"**：`effectiveFrom > current.validFrom` 才切 `valid_to`；
   相等或更早（计划态翻转、事后更正）只闭合 `transaction_to`，`valid_to` 不动 ——
   否则会得到 `valid_from == valid_to` 的空区间，违反 `ck_org_unit_valid_range`。
2. **并发闭合用 CAS**：`WHERE version_no = ? AND transaction_to = 'infinity'`，受影响行数 ≠ 1 → 409
   （`TS-COM-2001` / org 覆写为 `TS-ORG-2002`）。不用 `SELECT ... FOR UPDATE`，避免长事务持锁。
3. **内核与 ORM 解耦**：接口 + 抽象模板 + 谓词生成器；SQL 只在 `TemporalSqlBuilder` 与各域 Mapper XML 两处，
   后者有一致性测试。换 jOOQ/JPA 只新增一个模板子类（A9 守护内核不 import MyBatis/Web）。

## 4. 契约对齐（P0 接口契约 v1.0）

已按冻结件实现/冻结的类型：

| 契约 | 类型 | 说明 |
| :-- | :-- | :-- |
| §0.1 信封 | `ApiResponse` | `code="OK"`、`message`、`data`、`trace_id`；失败时 `data` 可带结构化载荷 |
| §0.1 分页 | `PageResult` | `items/total/page/size` |
| §2 树节点 | `OrgTreeNode` | **12 字段**，`parent_id` 扁平，**不提供 children 嵌套** |
| §2 树响应 | `OrgTreeResponse` | `nodes/as_of/as_known_at/policy_version` |
| §3 建部门 | `CreateOrgUnitRequest` | `org_code/org_name/org_nature/parent_id/view_code/legal_entity_id?/effect_date?/ext?`，**无 tenant_id** |
| §3 改部门 | `UpdateOrgUnitRequest` | **只含 `org_name/ext`**（PUT）；`legal_entity_id` 已删除，法人变更走变更工单 |
| §3 详情 | `OrgUnitResponse` | 节点字段 + 时态/法人/负责人；`valid_to=null` 表示"至今" |
| §3 409 | `OrgConflictData` / `OrgCodeOccupiedData` | `conflict_field+existing_org_name`（1001）/ `occupied_by_org_name`（1005） |
| §4 预览请求 | `ChangePreviewRequest` + `ChangeSourceSpec` | `change_type/target_org_unit_id/sources/effect_date/member_plan` |
| §4 预览响应 | `ChangePreviewResponse` | 五段：`blockings/warnings/infos/summary/items` |
| §4 汇总 | `ChangeSummary` | 6 个数字（`affected_people/roles_lost/reporting_pending/orphan_policies/blocking_count/estimated_ms`） |
| §4 明细 | `ChangeImpactItem` | `item_id` + 8 个业务字段（共 9 键）；`after_state` 为对象 |
| §4 提示项 | `ChangeIssue` | `code/level/message/fix_hint`，warnings 额外 `acknowledged` |
| §5 提交/执行 | `ChangeSubmitRequest` / `ChangeSubmitResponse` | 提交与执行是两个动作，未合并 |
| §5 409 | `ChangeConflictData` | `conflict_change_no/status/operator`，错误码 `TS-CNG-1001` |
| §1 当前用户 | `MeResponse` | 含 `policy_version`、`as_of_mode_allowed` |
| §7 鉴权 | `CheckRequest` / `CheckResponse` / `RowFilter` / `RowFilterOp` | `op ∈ {ALL,IN,UNDER,EQ}`；`ALL` 强制 `value=null`，**禁止空数组** |

JSON 命名统一由 `spring.jackson.property-naming-strategy=SNAKE_CASE` 输出（`trace_id`、`org_unit_id`、
`entity_version`），与 outbox 幂等键 `payload->>'entity_version'` 一致。

### 4.1 裁决结果（5 条已全部闭环）

| # | 裁决 | 落地方式 |
| :-- | :-- | :-- |
| 1 | `legal_entity_id` 不走 PUT | **从 DTO 删除该字段**（不是保留后拒绝）；需要改法人时引导到"发起变更"。409 只表示并发冲突，不挪用 |
| 2 | `items` = `item_id` + 8 个业务字段 | 保留 `item_id`：提交时靠它回传"用户勾选结果"，否则无法知道取消了哪一行 |
| 3 | `after_state` 用对象 | 按契约用 `Map`；前端 `types/change.ts` 已通知同步 |
| 4 | 错误码改为 `TS-<域>-<4位序号>` | 按契约 §0.3 重建，15 条 1:1，删除 `TS-ORG-409` 等旧码（见 §4.2） |
| 5 | 节点字段以契约为准 | 12 字段扁平结构；`parent_id` 是 API 派生字段（库中没有），LATERAL 实现保留 |

### 4.2 错误码（契约 §0.3，15 条 1:1）

| 段 | 枚举 | 条数 | 码 |
| :-- | :-- | :-- | :-- |
| `TS-AUTH-` | `AuthErrorCode` | 2 | 1001 未登录 401 / 1002 无权限 403 |
| `TS-ORG-` | `OrgErrorCode` | 5 | 1001 编码重复 409 / 1002 有在职 422 / 1003 有子部门 422 / 1004 视图不允许该性质 400 / 1005 编码被历史占用 409 |
| `TS-ASG-` | `AssignErrorCode` | 2 | 1001 主任职冲突 409 / 1002 汇报成环 422 |
| `TS-AUTHZ-` | `AuthzErrorCode` | 2 | 1001 上下文缺失 400 / 1002 DENY（**HTTP 200，不是错误**） |
| `TS-CNG-` | `ChangeErrorCode` | 2 | 1001 进行中变更 409 / 1002 规则阻断 422 |
| `TS-INT-` | `IntegrationErrorCode` | 1 | 1001 NC 拒绝 502 |
| `TS-COM-` | `CommonErrorCode` | 1 | 1001 未预期异常 500 |

**另外 9 条内核码（`KernelErrorCode`，`TS-COM-9xxx`，显式非契约）**：
参数不合法 / 时态窗口非法 / 时态区间非法 / 租户缺失 / 资源不存在 / CAS 冲突 / 列不可变 /
仅系统可写列 / 原地 UPDATE。它们只用于开发与运维诊断；P0 接口对外前必须映射成契约码
（如编码重复 → `TS-ORG-1001`），不允许直接吐给前端。

**纪律**：新增任何对外错误码，必须先在《P0 接口契约》§0.3 登记，再回来加常量；9xxx 只需架构评审。

## 5. `org_code_registry`（W2 落地，不进 11/06 结构冻结）

**语义**：把 U01"编码永不复用"从服务层约定升级为数据库硬约束。

- **谁写**：仅 org 域，且必须与 `org_unit` 首次创建**同一事务**；
- **何时写**：仅"该编码第一次出现"时写一次，此后终身只读（不随版本递增、不随变量改名）；
- **回填**：初始化时按 `org_unit` 历史全量回填，同一 `(tenant_id, org_code)` 取最早 `org_unit_id`；
- **永不删除**：即使组织被 DISSOLVED，登记行保留 —— 这正是"永不复用"的载体；
- **与现有 `uk_org_unit_code`（热行部分唯一索引）的关系**：热行索引保证"当前只有一个实体用这个编码"，
  登记表保证"历史上从未有别的实体用过"。两者缺一不可。

草案（**不要现在写进 `platform/sql`**，W2 与 UAT-2 的虚拟域隔离触发器同批，作为 `V9__guards.sql`）：

```sql
-- 编码登记簿：只增不删
CREATE TABLE IF NOT EXISTS orgauth_org.org_code_registry (
    tenant_id      VARCHAR(32)  NOT NULL,
    org_code       VARCHAR(64)  NOT NULL,
    org_unit_id    VARCHAR(32)  NOT NULL,          -- 首次使用者，永不变更
    registered_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    registered_by  VARCHAR(32)  NOT NULL DEFAULT 'SYSTEM',
    CONSTRAINT pk_org_code_registry PRIMARY KEY (tenant_id, org_code),
    CONSTRAINT fk_ocrg_unit FOREIGN KEY (org_unit_id) REFERENCES orgauth_org.org_unit (org_unit_id)
);
COMMENT ON TABLE orgauth_org.org_code_registry IS '组织编码登记簿：编码全局唯一且永不复用（含已撤销），只增不删';

-- 删除保护：任何 DELETE 直接抛错（G6 之外的第二道闸）
CREATE OR REPLACE FUNCTION orgauth_org.forbid_delete() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'org_code_registry 只增不删（U01 永不复用）';
END;
$$ LANGUAGE plpgsql;
DROP TRIGGER IF EXISTS trg_ocrg_no_delete ON orgauth_org.org_code_registry;
CREATE TRIGGER trg_ocrg_no_delete
    BEFORE DELETE ON orgauth_org.org_code_registry
    FOR EACH ROW EXECUTE FUNCTION orgauth_org.forbid_delete();

-- 回填：按历史全量，同一编码取最早出现的那一行
INSERT INTO orgauth_org.org_code_registry (tenant_id, org_code, org_unit_id, registered_at)
SELECT DISTINCT ON (tenant_id, org_code) tenant_id, org_code, org_unit_id, created_at
FROM orgauth_org.org_unit
ORDER BY tenant_id, org_code, created_at, version_no
ON CONFLICT (tenant_id, org_code) DO NOTHING;
```

配套应用层改动（W2）：`OrgUnitAppService#create` 先 `INSERT ... ON CONFLICT DO NOTHING` 抢登记，
`affected == 0` 即编码已被历史占用 → `409 TS-ORG-1005`（即使占用者是已撤销组织）。

## 6. 测试

| 类 | 覆盖 |
| :-- | :-- |
| `RealTimeCorrectionTest` | **F3-1** 认识时间纠正：同 `valid_from` 只闭合 tx 轴，valid 区间不变，不产生空区间 |
| `PlannedFlipTest` | **F3-2** 计划态翻转：旧行 SUPERSEDED + tx 闭合、新行 ACTIVE，任一时点 `count(*)=1` |
| `ConcurrentCloseConflictTest` | **F3-3** CAS 冲突：两线程同 `version_no` 闭合，恰好一个成功、另一个 409（非 500、非静默） |
| `TemporalSqlBuilderTest` / `TemporalQueryTest` / `TemporalEntityTest` / `TemporalWriteGuardTest` | 谓词、窗口校验、闭开区间、列不可变 |
| `OrgUnitTemporalSqlTest` | Mapper XML 与内核谓词一致（比较符号/哨兵/唯一 UPDATE 白名单） |
| `OrgUnitColumnPolicyTest` | yml 里配置的列必须真实存在于实体快照（否则守卫 fail-open） |

前 3 个用 `orgauth-test` 的内存仓储 + 可拨时钟，不依赖 Docker；真库约束（GiST/RLS/infinity）留给 G3 集成测试。

## 7. 仍未实现（按优先级）

1. 计划态翻转 Job（`record_status='PLANNED' AND valid_from <= now()`，`WriteActor.SYSTEM_JOB`）。
2. outbox 投递器（`status IN ('NEW','SENT')` 的 `FOR UPDATE SKIP LOCKED`、退避、`dead_letter`）。
3. `core.spi` 实现类（`PartyQueryService` / `TenantQueryService`）。
4. `org_hierarchy` 写入：建部门时同事务写层级关系 + `ltree path` + 视图合法性（C08/D-4）。
5. `org_code_registry`（本文 §5，W2）。
6. `GET /org-tree`、`POST /org-changes/preview|/org-changes|/{id}/execute`、`/auth/me`、`/check` 端点。
7. `position_count` / `legal_entity_name` / `leader_*` / `headcount` 的跨域聚合（走 spi，禁止 JOIN）。
8. 操作人上下文（`currentActorId()` 现返回 null）。
9. RLS 受限角色集成测试（容器 superuser 会 BYPASS RLS）。
10. core 域 DDL 与实体（现只有 `party` 占位）。
11. springdoc / OpenAPI 与 G8 breaking change 检测；CI G1/G3-G8。
12. `orgauth-sdk-java` / `orgauth-adapter-nc` / `deploy/`。

## 8. 评审关注点

1. **主键**：`(id, version_no)`，已确认不加 rowId。
2. **U01**：热行部分唯一索引 + `org_code_registry`（§5）。
3. **`record_status` 属系统写**：业务 PATCH 无法触碰；翻转/变更执行器以 `WriteActor` 提权。
4. **`@EnableTransactionManagement(order = 0)` + RLS 切面 `LOWEST_PRECEDENCE`**：顺序反了 `SET LOCAL` 会静默失效，
   切面已改为"无事务即抛异常"。
5. **`org_unit` 没有 `parent_id` 列**：层级在 `org_hierarchy`，Mapper 用 LATERAL 子查询派生；
   多视图下同一 child 有多个 parent，`parent_id` 的语义需按 `view_code` 解释（待裁决）。
6. **两代 DDL 并存**：`platform/sql` 下 `V0__extensions.sql` + 子目录 `V1__org.sql` 等是旧版（schema `org`/`core`），
   V1-V8 是新版（schema `orgauth_*`，ADR-005）。建议 DDL 组删除旧版，否则任何递归扫描都会撞版本号。

## 9. 禁止事项（已在代码/门禁里挡住）

- 原地 `UPDATE` 业务字段：接口不存在，`TemporalWriteGuard.assertClosureColumns` 兜底，G6 扫描；
- 物理 `DELETE`：映射为 `close`；
- 时态字段出现在请求 DTO：5 个 Request 里都没有 `transaction_*` / `version_no`；
- `domain` 依赖 Spring Web / MyBatis：A3；`domain` 反向依赖 app/infra：A10；
- 跨域注入 Mapper / 跨域 JOIN：A5 + `@MapperScan` 只扫本域；
- 模块自带 Flyway 脚本：本文 §0。
