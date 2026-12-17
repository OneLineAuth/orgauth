# OrgAuth· Flyway 脚本集 v1.1 · 使用说明

> 依据：`OrgAuth_DDL冻结包_列可变性与约束清单_v1.0-RC1.md`（唯一权威）+ `OrgAuth_Architecture_Design_v1.3.md` + `OrgAuth_B3_变更影响预览与迁移规则_v1.0.md`
> Schema 命名：ADR-005 → `orgauth_core` / `orgauth_org` / `orgauth_assign` / `orgauth_authz` / `orgauth_int`
> **2026-11-17 更新**：基线已到 **V34（迁移版本台账）**。下文的 v1.1 文件清单是历史快照；实际迁移顺序
> Windows 以 `run-all.ps1` 的 `$files` 为准、Linux 以目录 `V*.sql` 的 `sort -V` 为准；
> 跨库是否齐平以 `platform/scripts/db-inventory.ps1` 为准。

## 0.0 重跑语义（run-all 不做版本跳过）

`run-all` **不做版本跳过**：它每次执行全部 `V*.sql`，靠脚本自身幂等；
台账 `orgauth_core.schema_migration` 只记录“这套脚本在这个库上跑过”，
不用于跳过。若某个脚本被改成非幂等，重跑会重复插入——所以新增迁移必须保持幂等。

回归断言：`platform/scripts/demo/verify-rerun-idempotent.ps1`（重跑前后 7 张关键表行数必须一致）。

## 0. 迁移台账与环境清单（必读）

### 0.1 哪些库需要迁移

| 库 | 用途 | 说明 |
| :-- | :-- | :-- |
| `orgauth` | 开发 / 演示 | 日常联调与 demo 数据；演示库，CI 只读不写 |
| `orgauth_it` | 约束测试（IT） | `platform/test` 的约束用例，随机 tenant |
| `orgauth_move_it` | 移动 / 拆分测试（IT） | MOVE / LEVEL / SPLIT / 详情用例，随机 tenant |
| 部署环境（各环境库） | 真实部署 | 部署流水线 / 部署机按同一份 `V*.sql` 清单执行 |

仓库入口：Windows 是 `run-all.ps1`，Linux / 部署包是 `run-all.sh`（**语义一致**，
都写同一张台账）。因此每个库自己用 `orgauth_core.schema_migration` 记录"跑到哪一版"：
运行器每成功执行一个 V 文件，立即写入一行（`INSERT ... ON CONFLICT (version) DO NOTHING`）。

> **新增迁移后，对所有库跑一次对应平台的运行器，然后跑 `db-inventory.ps1` 确认齐平。**

```powershell
# 1) 建库（run-all 不自动建库！新环境先 createdb）
createdb -h 127.0.0.1 -U postgres orgauth

# 2) 迁移 + 自动补台账（迁移本身幂等，旧库重跑即可）
pwsh ./run-all.ps1 `
  -ConnectionString "host=127.0.0.1 port=5432 dbname=orgauth user=postgres" `
  -Password "******" -PsqlPath "D:\SoftWare\install\PostGreSQL13\bin\psql.exe"

# 3) 跨库清单：全部"齐平"且退出码 0 才算过
pwsh ../scripts/db-inventory.ps1 `
  -PgBin "D:\SoftWare\install\PostGreSQL13\bin" -Password "******"
```

`db-inventory.ps1` 输出（可直接贴工单）：

| 库 | 最新版本 | 已应用 | 期望 | 业务表 | RLS | V34台账 | 状态 | 缺失版本 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| orgauth | V34 | 34 | 34 | 57 | 53 | 是 | 齐平 | - |
| orgauth_it | V34 | 34 | 34 | 57 | 53 | 是 | 齐平 | - |

退出码：`0` 全部齐平；`3` 至少一个库落后（与 run-all 的孤儿检查同语义）；`2` 执行异常。
默认自动发现所有名字以 `orgauth` 开头的库（排除 `template*`）；也可用
`-Databases 'orgauth,orgauth_it'` 指定。CI 已作为第 7 步接入：任一库落后即判 CI 失败。

### 0.2 常见坑

1. **BOM**：含中文的 `.ps1` 必须是 **UTF-8 with BOM**（`EF BB BF`）。Windows PowerShell 5.1
   对无 BOM 的 UTF-8 按 ANSI 解码，中文变乱码 → 语法错误 → 表现为"迁移跑不起来"。
   `ci.ps1` 开头的 BOM 守卫会直接判失败。
2. **库未跟上迁移清单**：`schema_migration` 缺行 / 缺表就是落后。不要手工补 DDL，
   对该库重跑一次对应平台的运行器（`run-all.ps1` / `run-all.sh`，幂等 +
   `ON CONFLICT DO NOTHING` 自动补齐台账），再用 `db-inventory.ps1` 确认。
   落后库的典型症状是运行期缺表/缺列（例如 V31–V33）。
3. **运行器不自动建库**：`run-all.ps1` / `run-all.sh` 只执行 SQL，不会 `CREATE DATABASE`。报
   `database "xxx" does not exist` 时先 `createdb`（或让 DBA 建库并授权）。
4. **孤儿迁移**：Windows 侧新增 `V*.sql` 后忘了加进 `run-all.ps1` 的 `$files`，脚本会打印
   "孤儿迁移"并以退出码 3 停止；Linux 侧目录即清单，没有这一层遗漏，但"目录有、台账无"
   仍会被运行器以退出码 3 拦下。
5. **手工 psql 不写台账**：只有两个运行器会登记 `schema_migration`。绕过它们直接
   `psql -f Vxx.sql`（或自写 for 循环）后，清单会如实报告"落后"——这是预期行为，
   请回到运行器。
6. **`schema_migration` 故意不做 RLS**：它没有 `tenant_id`，是实例级元数据；套租户策略会让
   漏设 `app.current_tenant` 时台账返回 0 行，把"落后"伪装成"齐平"。改为最小授权
   （migrator 读写、audit 只读、app 不可见、不授 DELETE/TRUNCATE）。

### 0.3 Windows / Linux 两个运行器（语义一致，都必须写台账）

| 平台 | 入口 | 迁移清单来源 |
| :-- | :-- | :-- |
| Windows | `platform/sql/run-all.ps1` | 脚本内 `$files` 清单（并做清单 vs 目录的孤儿检查） |
| Linux / 部署包 | `platform/sql/run-all.sh` | 目录里的 `V*.sql`，按 `sort -V` 自然序 |

两者**语义一致**（不是各写一套循环）：

- 顺序执行 `V1 … V34`；任一迁移失败立即停止并打印失败文件名；
- 每成功一个 V 文件，立即写台账 `orgauth_core.schema_migration`，语句固定为
  `INSERT ... ON CONFLICT (version) DO NOTHING`——重跑或给旧库补登都幂等；
- 执行完做"目录 vs 台账"一致性检查：目录里有、台账里没有 → 列出并以退出码 3 结束；
- 末尾执行 `checks/verify.sql`，按**行尾** `| PASS` / `| FAIL` 判定（行尾锚定，
  避免 `grep '| FAIL '` 依赖尾随空格导致的假绿），有 FAIL 即失败。

Linux 用法：

```bash
cd platform/sql
chmod +x run-all.sh
./run-all.sh --host 127.0.0.1 --port 5432 --db orgauth \
  --user orgauth_migrator --password '******' \
  [--psql /usr/pgsql-16/bin/psql]

# 也可以把口令放环境变量（推荐：不出现在 ps / history）
PGPASSWORD='******' ./run-all.sh --host 127.0.0.1 --db orgauth --user orgauth_migrator
```

`run-all.sh` 退出码约定：

| 退出码 | 含义 |
| :-- | :-- |
| `0` | 迁移全部成功 + 台账齐平 + verify 全 PASS |
| `2` | 迁移失败（已停止，打印失败文件与 psql 输出尾部） |
| `3` | 台账落后 / 孤儿：目录有 `V*.sql` 但台账无对应版本（含台账表根本不存在） |
| `4` | verify 未通过：有行尾 `\| FAIL`，或一行 PASS 都解析不到，或查询执行失败 |
| `64` | 参数用法错误 |

> `run-all.ps1` 的 3 / 4 语义与上表相同；迁移失败时它透传 psql 的退出码（未统一为 2）。

**V34 之前的台账引导**：`run-all.sh` 不预先建表。V1–V33 执行时台账表还不存在，脚本
跳过写入并记住已成功的版本；等 V34 建表成功后，把前面所有已成功版本**一次性补登**。
所以首次装完的库天然拥有 V1..V34 全量台账，不需要手工 backfill。写入失败只告警、
不中断迁移（缺行最终由退出码 3 的孤儿检查暴露）。

> **不要绕过运行器。** 在部署脚本里手写
> `for f in V*.sql; do psql -f "$f"; done` 只执行 DDL、不写台账：库结构是全的，
> 但 `db-inventory` 会如实报告"台账 0 行 / 落后"，运维会误判该库需要重装。
> `deploy/bundle/install.sh` 与 `deploy/install-v2.sh` 已改为直接调用 `run-all.sh`。
> 修复已有库只需重跑一次运行器（幂等，`ON CONFLICT DO NOTHING`），**不要**手工补
> DDL、也不要手工 INSERT 台账。

## 1. 文件清单与执行顺序

```
platform/sql/
├── run-all.ps1                 -- Windows 一键建库（与 run-all.sh 语义一致）
├── run-all.sh                  -- Linux / 部署包一键迁移（同一套台账与验收）
├── V1__bootstrap.sql           -- 4 个扩展 + 5 个 schema
├── V2__core.sql                -- tenant / legal_entity / party / custom_field_schema /
│                                  module_registry / tenant_module_license / audit_log /
│                                  outbox_message / dead_letter
├── V3__org.sql                 -- org_view_definition / org_unit / position / org_hierarchy /
│                                  org_change_event / org_change_mapping / org_change_impact_item /
│                                  org_change_lock / org_structure_version
├── V4__assign.sql              -- assignment / org_membership / reporting_relationship
├── V5__authz.sql               -- resource_type / permission / role / role_permission /
│                                  scope_policy / role_scope_policy / role_assignment /
│                                  authz_decision_log（按月分区）
├── V6__integration.sql         -- integration_mapping
├── V7__rls.sql                 -- 4 个 DB 角色 + 授权 + 28 张表 RLS
├── V8__seed.sql                -- 默认视图 / 系统资源与权限 / 示例角色
├── V9__guards.sql              -- 组织编码登记表 + 复用护栏
├── V10__change_materialized.sql -- 变更工单物化标记（材料化驱动器用）
├── V11__change_no.sql          -- 变更单号落库（唯一 + 可检索）
├── V12 … V33                   -- 变更执行日志 / authz 快照 / 导入批次 / 隔离单元 /
│                                  集合授权 / 性能聚合 / 字段级规则等（详见文件名与 run-all 清单）
├── V34__schema_migration.sql   -- 迁移版本台账（本文件 0.1 节的 orgauth_core.schema_migration）
├── ../scripts/db-inventory.ps1 -- 跨库版本清单 / 落后检查（CI 第 7 步）
└── checks/
    ├── verify.sql              -- 结构验收（69 项，全部 PASS）
    ├── orphan_check.sql        -- 逻辑外键孤儿检查（合计必须为 0，CI 每日跑）
    └── hierarchy_integrity.sql -- 组织层级完整性（H1–H5）
```

**唯一执行方式**（建库/升级只跑对应的那一条，不要手写循环）：

```powershell
# Windows
pwsh ./run-all.ps1 `
  -ConnectionString "host=127.0.0.1 port=5432 dbname=orgauth user=orgauth_migrator" `
  -Password "******"
```

```bash
# Linux / 部署包（细节见 0.3）
./run-all.sh --host 127.0.0.1 --port 5432 --db orgauth \
  --user orgauth_migrator --password '******'
```

脚本内部按 `V1 → … → V34` 顺序执行（Windows 顺序以 `run-all.ps1` 的 `$files` 为准，
Linux 以目录自然序为准），`psql -v ON_ERROR_STOP=1`，任一步失败立即停止并打印失败文件；
每成功一个文件就登记一行台账；全部执行完后做"目录 vs 台账"一致性校验，并执行
`checks/verify.sql` 结构验收（Windows 的 `run-all.ps1` 另跑 `checks/orphan_check.sql`
逻辑外键孤儿检查）。

## 2. Flyway 接法（单实例、单 history 表）

```properties
spring.flyway.enabled=true
spring.flyway.locations=filesystem:platform/sql
spring.flyway.default-schema=public
spring.flyway.table=flyway_schema_history
spring.flyway.baseline-on-migrate=false
```

- 版本号全局唯一（V1..V34），不再按 schema 分目录，**禁止**再出现同名 V1。
- history 表留在 `public`（不新建 orgauth_meta，少一个生效因素）。
- 跨 schema 编排顺序由版本号保证：V7(RLS)/V8(seed) 必然在全部业务表之后。
- v1.1 物理拆库时，再由各服务接管自己的 schema 与 history 表。

## 3. 两条强制规则（业务侧必须遵守，DB 兜不住）

### 3.1 编码复用校验必须查全表

`org_code`(U01) / `position_code`(U02) 的唯一约束是 **部分唯一索引**：

```sql
CREATE UNIQUE INDEX uk_org_unit_code ON orgauth_org.org_unit (tenant_id, org_code)
  WHERE transaction_to = 'infinity'::timestamptz;
```

它只保证「当前认知行」唯一，**历史版本行不在索引内**。因此：

> **强制规则：编码复用校验（新建组织/岗位前查重）必须查全表（含全部历史版本），
> 不得只查 `transaction_to='infinity'` 的当前行。**
> 判定 SQL：`SELECT 1 FROM orgauth_org.org_unit WHERE tenant_id = :t AND org_code = :code LIMIT 1;`
> —— 只要查到任意一行（无论哪个版本、是否已撤销），即视为「编码已使用，永不复用」。

「永不复用（含已撤销节点）」这条业务规则由 **服务层校验 + 本规则** 兜住，数据库侧只做最后一道当前行保险。

### 3.2 时态表不建物理外键 → 必须跑孤儿检查

时态表主键为 `(业务ID, version_no)`，故 `assignment.org_unit_id`、`role_assignment.carrier_id` 等**引用时态表的列不建 FK**。
补偿手段：`checks/orphan_check.sql`（11 条逻辑外键 + 合计行），**CI 每日执行，合计必须为 0**。

## 4. 分区策略（authz_decision_log）

- 分区键 `created_at`，`NOT NULL DEFAULT now()`（分区键不可为空，F4 已确认）。
- 预建 `2026-11 / 2026-12 / 2027-01` 三个自然月分区（东八区边界，带 `+08` 偏移量，不依赖会话 `TimeZone`）。
- 超出范围的数据落 **DEFAULT 分区**（`authz_decision_log_default`），保证写入不失败。
- **DBA 每季度补建未来 3 个月的月分区**，并把 DEFAULT 分区中的历史数据迁回对应月分区（`ALTER TABLE ... ATTACH PARTITION` 需按边界拆分）。
- 冷分区直接 `DROP`（外置归档/ClickHouse），不删父表。

## 5. 幂等性与重跑

| 对象 | 幂等手段 |
| :-- | :-- |
| schema / 扩展 / 表 / 索引 | `IF NOT EXISTS` |
| 分区 | `DO` + `to_regclass` 判存在 |
| 角色 | `pg_roles` 判存在 |
| RLS 策略 | `DROP POLICY IF EXISTS` + `CREATE POLICY`（PG 无 `CREATE POLICY IF NOT EXISTS`） |
| 种子 | `INSERT ... ON CONFLICT DO NOTHING` |
| 迁移台账 | 每文件执行成功后 `INSERT ... ON CONFLICT (version) DO NOTHING`（旧库重跑即补齐） |

重跑语义：**首次创建生效**——表已存在时其列/约束不会被补建。结构变更请新建下一个 `V35__`（或更高）变更单，并同步 `checks/verify.sql` 的期望值（Windows 还要同步 `run-all.ps1` 的 `$files`；Linux 目录即清单）。

## 6. 遗留文件清理（v1.0 → v1.1）

v1.0 的 `V0__extensions.sql`、`V2__rls.sql`、`V3__seed.sql` 与 `core/ org/ assign/ authz/ integration/` 子目录会与新版本号冲突。
`run-all.ps1` 第 0 步会自动移除它们（`-SkipLegacyClean` 可跳过）。若手工执行 psql，请先删除：

```powershell
Remove-Item V0__extensions.sql, V2__rls.sql, V3__seed.sql -Force
Remove-Item core, org, assign, authz, integration -Recurse -Force
```

## 7. 环境前置

| 项 | 要求 |
| :-- | :-- |
| PostgreSQL | 14+（`btree_gist`/`ltree`/`PARTITION OF`/`to_regclass`） |
| 迁移账号 | `CREATEROLE`；设置 `BYPASSRLS` 需超级用户（无权限时降级 WARNING，由 DBA 补执行） |
| 应用连接 | `orgauth_app`，事务开始处 `SET LOCAL app.current_tenant = :tenant_id;`，**禁止会话级 SET** |
| 客户端 | PowerShell 7+（`pwsh`）与 `psql`（服务端 contrib 需含 ltree/btree_gist/pgcrypto/pg_trgm） |

## 8. 静态检查清单

```sql
-- G5 门禁：时态列必须是 timestamptz（必须 0 行）
SELECT table_schema, table_name, column_name, data_type
  FROM information_schema.columns
 WHERE table_schema IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
   AND column_name IN ('valid_from','valid_to','transaction_from','transaction_to')
   AND data_type <> 'timestamp with time zone';

-- C16：表注释缺失
SELECT n.nspname, c.relname
  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
 WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
   AND c.relkind IN ('r','p') AND NOT c.relispartition
   AND obj_description(c.oid, 'pg_class') IS NULL;
```

## 9. 执行验证

1. V1–V34 已在本地 PostgreSQL 13 上实测：空库从零建库、已有库重跑、旧库补台账均通过。
2. 排他约束内联在建表语句中，表已存在时不会补建。
3. `EXCLUDE` 依赖 `btree_gist`（V1 已建）；`tstzrange(valid_from, valid_to)` 为 `[)` 闭开区间，`'infinity'` 时上界为无穷。
4. 首次试跑建议：`createdb` → 对应平台的运行器（`run-all.ps1` / `run-all.sh`）→ 核对 `checks/verify.sql` 是否全 PASS → `db-inventory.ps1` 是否齐平。

## 10. 历史数据修复：孤立组织部门（2026-11-19）

早期 `POST /api/v1/org-units` 只写 `org_unit`、不写 `org_hierarchy`，导致部门创建成功但任何视图树都查不到。
代码已修复（同一事务写层级行）；历史数据用 **`repair-orphan-org-hierarchy.sql`** 补齐：

- 只处理 `transaction_to = 'infinity'` 的当前版本，且 `org_hierarchy` 中没有任何版本记录的节点；
- 统一补挂到该租户 **ADMIN 视图根**：`parent_id = NULL`、`depth = 1`、`path = org_unit_id`，`valid_from` 取该版本；
- 已撤销（DISSOLVED）节点也会补挂（树查询仍按 lifecycle 过滤，不会让它“复活”）；
- 脚本幂等：先打印逐租户清单（带 RLS 上下文），再 `INSERT ... ON CONFLICT DO NOTHING`，最后输出 `remaining_orphans`（必须为 0）。

