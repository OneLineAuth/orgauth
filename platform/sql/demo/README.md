# OrgAuth演示数据 · 示例集团（T-DEMO）

## 这套数据演示什么
- 组织层级：集团本部 → 电厂A/电厂B/新能源公司 → 部门 → 车间/班组，共 30 个节点。
- 非法人机构隔离：ROOT + IU_PLANTA/IU_PLANTB/IU_NEWENERGY 四个单元；电厂A、B、新能源各成单元。
- 一人多任职：P-ZHANGWEI 主职=电厂A-厂长，兼任集团燃料部-燃料部主任。
- 调岗历史：P-LIULI 集团审计部（2023-01 起）→ 集团战略部（2025-06）→ 电厂B检修部（2026-04），
  三段任职全部保留并各自结束，旧段不删（时间轴上能回放）。
- 时点口径（2026-11-19 修复）：`org_unit` / `org_hierarchy` / `position` 的 `valid_from`
  统一为 **2022-01-01**（`valid_to` 仍 `infinity`），早于全部任职（最早 2023-01）。
  修之前三张表都是 2026-01-01 生效，2024-06-01 只有 7 个人、0 岗位、0 组织——
  “人比他的部门早存在三年”。详细约定与自检见下面「时间基线（改演示数据前必读）」。
- 岗位（ADR-019 v1.6）：8 个岗位，覆盖集团燃料部/审计部/安全监察部、电厂A/B、新能源；
  8 条任职落了 `position_id`，9 条保持空岗位（用于演示“空岗位 = 无岗位授权来源”）。
- 岗位授权：`PLANT_MANAGER` 配在「电厂A-厂长」岗位（`carrier_type=POSITION`），
  另把 `DEPT_MANAGER` 配在「集团安全监察部-安全主管」、`AUDITOR` 配在「集团审计部-审计专员」，
  用三个岗位证明“授权跟岗位走”不是厂长专属。
- 集合授权：COL-FIRE 火电板块（2 厂 + 集团 3 部门）、COL-SAFETY 安全生产委员会（跨 3 家单位）。
- 角色：GROUP_ADMIN / PLANT_MANAGER / SECTOR_LEAD / AUDITOR / DEPT_MANAGER；权限、范围策略、隔离穿透齐备。
- 演示管理员：P-DEMO-001 在集团综合管理部有主任职，授 GROUP_ADMIN（全域），登录后即可进系统。
- 时间窗：`DEPT_MANAGER` 的岗位授权仅周一至周五 08:00–18:00 生效（Asia/Shanghai）；
  厂长岗位授权不带时间窗，保证任何开演时点都能演示 ALLOW。

## 时间基线（改演示数据前必读）

**一句话：组织有基线，人员有入职，调岗留历史——三者必须能对上同一个时点。**

| 约定 | 值 | 说明 |
|---|---|---|
| 组织基线 | **2022-01-01** | `org_unit` / `org_hierarchy` / `position` 的 `valid_from` 统一；`valid_to` 永远 `infinity`，**只动 `valid_from`** |
| 人员入职范围 | **≥ 2023-01-01** | 最早一条是刘丽进「集团审计部」（`ASG-LL-AUDIT-OLD`，2023-01）；新增人员不得早于组织基线 |
| 调岗历史 | 保留多段、逐段结束 | 刘丽 2023-01 审计部 → 2025-06 战略部 → 2026-04 电厂B检修部；旧段结束不删，**不要把所有任职压成同一天**（故事就没了） |
| 一人多任职 | 起始时间可以不同 | 张伟 2024-01 兼任集团燃料部 + 2025-03 主职电厂A厂长，两段并存 |

为什么基线是 2022-01-01（不是 2020）：时光机滑块最早只能拖到 `2020-01-01`。
基线取 2020 会让 `as_of=2021-01-01` 出现「组织 30 / 岗位 8 / 人员 0」（有部门没人），
是同一类不自洽的反向版本。基线必须落在 **「滑块最早日」与「最早任职日」之间**。

四个时点（`as_of` 按 UTC 当日零点，即前端 `as_of=YYYY-MM-DD` 的口径）：

| as_of | 人员 | 岗位 | 组织 | 说明 |
|---|---:|---:|---:|---|
| 2021-01-01 | 0 | 0 | 0 | 集团未成立，三者同为 0 |
| 2024-06-01 | 7 | 8 | 30 | 三者同时在场（刘丽此时在集团审计部） |
| 2026-06-01 | 14 | 8 | 30 | 全员到岗 |
| 2026-11-19 | 14 | 8 | 30 | 当前态 |

自检（`demo-seed.sql` 事务内，失败即整单回滚）：
1. 任一任职 `valid_from` < 其组织 `valid_from` → `RAISE EXCEPTION`（连违例 assignment_id 一起打印）；
2. 任一岗位 `valid_from` < 其所属组织 → 同上（同一类错误）；
3. `2021-01-01` 三者必须同为 0；`2024-06-01` 必须 组织 30 / 岗位 8 / 人员 >0；
4. 刘丽在 `2024-06-01` 必须在 `OU-GROUP-AUDIT`（防止调岗历史被压平）。

拍模板前 `demo-snapshot.ps1` 还会再断一次定稿态（岗位 8 / 已落岗位任职 8 / 空岗位 9 /
POSITION 授权 3 / 张伟厂长 / 邓可副厂长），不满足直接失败。

## 定稿态（demo-reset 从模板恢复后必须成立）
| 人物 | 主职 | 岗位 | 直配角色 | `org:read 电厂A` |
|---|---|---|---|---|
| P-ZHANGWEI 张伟 | 电厂A-厂长 | POS-PLANTA-MANAGER | 仅兼任任职上有 SECTOR_LEAD | **ALLOW**，`Sources:POSITION` |
| P-DENGKE 邓可 | 电厂A-副厂长 | POS-PLANTA-DEPUTY | 无 | **DENY**，`NO_GRANT_IN_DIMENSION` |

> 张伟有主职+兼任两条有效任职，`/check` 按契约必须显式传
> `subject.acting_assignment_id=ASG-ZW-PLANTA-MANAGER`（不得取并集）。

## 规模
| 组织节点 | 人员 | 任职 | 岗位 | 已落岗位任职 | 空岗位任职 | 集合 | 角色 | 范围策略 | 穿透授权 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 30 | 14 | 17 | 8 | 8 | 9 | 2 | 5 | 5 | 9 |

角色授权 9 条，其中 `carrier_type=POSITION` 3 条；带时间窗 1 条。

## 发布前清理测试租户残留
演示库长期被压测/场景/单次测试写入，会残留 `T-PERF`（28 万行）、`T-ACME`、
`T001`/`T002` 以及约 70 个 `T<十六进制>` 租户（实测 76 个 / 29 万行）。
发布前用 `demo-purge-tenants.sql` 清到只剩白名单：

- 白名单硬编码在脚本顶部：`T-DEMO`、`T-SYSTEM`（**永不删除**）。
- 删除范围：所有 `orgauth_*` schema 下、所有含 `tenant_id` 列的表；
  无 `tenant_id` 的表（`module_registry`、`schema_migration`）跳过并列出。
- 顺序：同一事务内 `SET LOCAL session_replication_role = replica` 关闭外键/触发器，
  删除后 `COMMIT` 自动恢复；脚本覆盖全部租户表，不留跨租户孤儿。
- 必须**超级用户**执行（FORCE RLS + replica + D9 门禁）。
- 幂等：重复执行第二次 0 行删除。

```powershell
$env:PGPASSWORD='<postgres 口令>'
# 干跑：只盘点、只读，不删任何行
psql -h 127.0.0.1 -U postgres -d orgauth -X -v ON_ERROR_STOP=1 `
  -f platform\sql\demo\demo-purge-tenants.sql
# 执行：必须显式确认
psql -h 127.0.0.1 -U postgres -d orgauth -X -v ON_ERROR_STOP=1 `
  -v confirm=I_UNDERSTAND -f platform\sql\demo\demo-purge-tenants.sql
```

拍模板时 `demo-snapshot.ps1` 会阻断式断言定稿态：岗位 8、已落岗位任职 8、空岗位 9、
POSITION 授权 3、张伟主职=电厂A厂长、该岗位已授 `PLANT_MANAGER`、邓可=副厂长；
不满足直接失败，避免把“测试残留”拍进模板。快照是整库 TEMPLATE 复制，
`orgauth_org.position`、`assignment.position_id` 与 `role_assignment(POSITION)` 会原样进入
`orgauth_demo_template`。

## 重置与验收
```powershell
$env:ORGAUTH_PG_PASSWORD='<口令>'
psql -h 127.0.0.1 -U postgres -d orgauth -v ON_ERROR_STOP=1 -f platform\sql\demo\demo-seed.sql
psql -h 127.0.0.1 -U postgres -d orgauth -v ON_ERROR_STOP=1 -f platform\sql\checks\verify.sql
```
- `demo-seed.sql` 幂等：连续执行两次行数不变；结束打印各表行数（含 `position`、
  `assignment_with_position`、`assignment_empty_position`、`role_assignment_position`），
  并在事务内自检：岗位 8 / 已落岗位任职 8 / 空岗位任职 9 / POSITION 授权 3 / 角色 5，
  “张伟主职=电厂A厂长且该岗位已授 PLANT_MANAGER、邓可副厂长且无厂长来源、
  岗位→角色→权限→ORG_TREE 授权链完整”。
- `demo-fix-admin.sql`：只补 P-DEMO-001 任职 / GROUP_ADMIN / role:update / 快照，幂等，用于已有库的紧急修复。
- `demo-fix-perms.sql`：只补 5 个控制台权限码（`change:create`、`change:execute`、
  `resource:register`、`org:freeze`、`org:dissolve`）及其授予（GROUP_ADMIN 全授、
  PLANT_MANAGER 授 `change:create` + `org:freeze`、AUDITOR 只读不加），幂等；
  用于「按钮永远灰 / 缺少权限 resource:register」的已有库修复（新库由 `demo-seed.sql` 直接带齐）。
- `verify.sql` 全 PASS（当前脚本 75 项；V35 岗位断言 6 项在末尾）；数据全部在 T-DEMO，不新建租户。

## 四个关键实测（租户头 X-Tenant-Id: T-DEMO）
| 主体 / 请求 | decision | reason |
|---|---|---|
| 演示管理员 org:read 电厂A | ALLOW | `Role:GROUP_ADMIN`（全域 + 穿透） |
| 张伟（主职 ASG-ZW-PLANTA-MANAGER）org:read 电厂A | ALLOW | `Role:PLANT_MANAGER;Sources:POSITION` |
| 张伟 同一任职 org:read 电厂B | DENY | `ISOLATION_CROSS_UNIT` |
| 邓可（副厂长）org:read 电厂A | DENY | `NO_GRANT_IN_DIMENSION` |
| 张伟（换人后调岗采购专员）org:read 电厂A | DENY | `NO_GRANT_IN_DIMENSION` |
| 邓可（换人后接任厂长）org:read 电厂A | ALLOW | `Role:PLANT_MANAGER;Sources:POSITION` |
| 郭阳（审计专员岗位）org:read 电厂B | ALLOW | `Role:AUDITOR;Sources:POSITION` |
| 韩梅（安全主管岗位，工作时间）org:read 安全监察部 | ALLOW | `Role:DEPT_MANAGER;Sources:POSITION` |

## 岗位数据与换人演示（ADR-019 v1.6）
| position_id | 岗位编码 | 名称 | 所属组织 | 在岗 | 已配角色 |
|---|---|---|---|---|---:|
| 910000000000000001 | POS-GROUP-FUEL-DIR | 集团燃料部-燃料部主任 | 集团燃料部 | 1（张伟兼任） | — |
| 910000000000000002 | POS-PLANTA-MANAGER | 电厂A-厂长 | 电厂A | 1（张伟主职） | PLANT_MANAGER |
| 910000000000000003 | POS-PLANTA-DEPUTY | 电厂A-副厂长 | 电厂A | 1（邓可） | — |
| 910000000000000004 | POS-PLANTA-FUEL-BUYER | 电厂A燃料部-采购专员 | 电厂A燃料部 | 1（周强） | — |
| 910000000000000005 | POS-GROUP-AUDIT-SPEC | 集团审计部-审计专员 | 集团审计部 | 2（刘丽历史段 + 郭阳） | AUDITOR |
| 910000000000000006 | POS-GROUP-SAFETY-LEAD | 集团安全监察部-安全主管 | 集团安全监察部 | 1（韩梅） | DEPT_MANAGER |
| 910000000000000007 | POS-PLANTB-MANAGER | 电厂B-厂长 | 电厂B | 1（钱进） | — |
| 910000000000000008 | POS-NE-OPS-DIR | 新能源生产运营部主任 | 新能源生产运营部 | 0（空岗位样本） | — |

**换人演示（10 分钟）**
1. 角色权限 → `PLANT_MANAGER` → 「已分配岗位」→ 可见 `电厂A-厂长`（POSITION 来源）→ 保存。
2. 张伟（主职 `ASG-ZW-PLANTA-MANAGER`）`org:read 电厂A` → ALLOW，reason 带 `;Sources:POSITION`。
3. 把张伟调岗到「电厂A燃料部-采购专员」；再把邓可调入「电厂A-厂长」。
4. 张伟 → DENY（`NO_GRANT_IN_DIMENSION`）；邓可 → ALLOW（`Sources:POSITION`）。
   `role_assignment` 中 `carrier_type='POSITION' AND carrier_id='910000000000000002'` 始终是 **1 行**：
   换人不需要重配，授权行数不变。
5. 空岗位样本：新能源生产运营部主任之下无人；任何岗位留空的任职都不会获得岗位授权。

## 演示动线
组织树看层级 → 隔离单元看电厂A/B → 张伟的两条任职 → 刘丽的调岗历史 → 岗位管理看「在岗/空岗位」→
角色页「已分配岗位」看厂长岗位授权 → 权限沙箱验证张伟 ALLOW / 邓可 DENY → 换人后再验 → 管理员恢复全域。
完整台词见 `platform/docs/演示/岗位授权演示脚本_v1.0.md`。

> 注：ltree label 只允许下划线，`org_hierarchy.path` 中 `OU-PLANTA` 写作 `OU_PLANTA`；业务 ID 不变。
