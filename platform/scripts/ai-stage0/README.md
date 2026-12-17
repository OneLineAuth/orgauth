# AI 适配阶段 0 · 验收脚本（as_of 生效）

> 用途：验收阶段 0 的四条 as_of 场景。
> 设计为**可真跑、可反复跑**：每次先删后建一个独立租户 `T-ASOF-DEMO` 的夹具，不碰演示库既有数据。

## 文件

| 文件 | 说明 |
|:--|:--|
| `fixture.sql` | 确定性夹具：造一次"部门拆分"（拆分前 `OU_ASOF_DEPT_OLD`，拆分后 `OU_ASOF_DEPT1/2`），只写 `orgauth_authz.authz_*_snapshot` 等快照表 |
| `asof-acceptance.sh` | Linux / 部署环境（bash + curl + psql） |
| `asof-acceptance.ps1` | Windows（PowerShell 5.1+；**必须是 UTF-8 with BOM**，否则 5.1 按 ANSI 解码中文会语法错误） |

## 前置

1. `psql` 可执行（本机 `D:\SoftWare\install\PostGreSQL13\bin\psql.exe`）。
2. 目标库已跑完全部迁移（至少 `V1–V37`）。
3. `orgauth-authz` 已启动并连到该库（默认 `http://127.0.0.1:18084`）。

```bash
# Linux
PGPASSWORD='******' ./asof-acceptance.sh \
  --base-url http://127.0.0.1:18084 \
  --db-host 127.0.0.1 --db-port 5432 --db orgauth --db-user postgres
```

```powershell
# Windows
.\asof-acceptance.ps1 -AuthzBaseUrl http://127.0.0.1:18084 `
  -PsqlPath 'D:\SoftWare\install\PostGreSQL13\bin\psql.exe' `
  -PgPort 5432 -Database orgauth -PgUser postgres -PgPassword '******'
```

`split_at` 缺省取"当前时间 - 30 天"；也可用 `-SplitAt` / `--split-at` 固定成某个历史时刻以便复现。

## 期望输出（本机实跑，2026-12-04）

```text
=== AI 阶段0 · 验收 B（as_of 生效） ===
split_at = 2026-11-04T02:00:00Z   as_of(前) = 2026-11-03T02:00:00Z   as_of(后) = 2026-11-05T02:00:00Z
--- 重建夹具（T-ASOF-DEMO）...
[PASS] ① as_of=2026-11-03T02:00:00Z（拆分前）
      HTTP 200   实际: OU_ASOF_ROOT,OU_ASOF_DEPT_OLD,OU_ASOF_SUB1
[PASS] ② as_of=2026-11-05T02:00:00Z（拆分后）
      HTTP 200   实际: OU_ASOF_ROOT,OU_ASOF_DEPT1,OU_ASOF_DEPT2
[PASS] ③ 不传 as_of（两轴取 now）
      HTTP 200   实际: OU_ASOF_ROOT,OU_ASOF_DEPT1,OU_ASOF_DEPT2
[PASS] ④ as_of=2026-12-05T02:57:22Z（未来）
      HTTP 400   实际: code=TS-COM-9001 reason=AS_OF_IN_FUTURE

验收 B：4/4 PASS
```

判读要点：

- ① 与 ② 的差异证明 `as_of` 真的进了 valid 轴（旧部门存在过、拆分后不再出现），
  而不是"两次都按今天的树展开、只是过滤了行"。
- ③ 与 ② 相同，证明**不传 `as_of` 时行为与改造前一致**（两轴都取 now）。
- ④ 是 fail-closed 的参数校验，不是 500，也不是"未来时点也照算"。

## 会写哪些数据

`fixture.sql` 只碰下面这些行（都带 `tenant_id = 'T-ASOF-DEMO'`，每次运行先 DELETE 再 INSERT）：

```
orgauth_core.tenant / party
orgauth_org.org_view_definition / org_unit / org_code_registry / isolation_unit
orgauth_org.org_isolation_membership
orgauth_assign.assignment
orgauth_authz.authz_org_view_snapshot
orgauth_authz.authz_org_path_snapshot
orgauth_authz.authz_assignment_snapshot
orgauth_authz.authz_org_isolation_snapshot
orgauth_authz.resource_type / permission / role
orgauth_authz.scope_policy / role_permission / role_scope_policy / role_assignment
```

写这些源表不是"为了验收 visible-orgs 好看"，而是让夹具**自洽**：
`checks/orphan_check.sql` 会校验
`assignment.org_unit_id → org_unit`、`role_assignment.carrier_id → assignment`，
只写 authz 快照会留下逻辑孤儿，把 CI 每日的孤儿检查打成非 0。
同理，`authz_org_isolation_snapshot` 也直接写（它在生产由快照消费者维护），
否则同租户上打 `/check` 会一律 `ISOLATION_UNRESOLVED`。

跑完不会自动清理（便于你手工 `psql` 复看）；不需要时执行：

```sql
SET app.current_tenant = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role_assignment  WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role_scope_policy WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role_permission  WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.scope_policy     WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.permission       WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.resource_type    WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.role             WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.authz_assignment_snapshot   WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.authz_org_path_snapshot     WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.authz_org_isolation_snapshot WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.isolation_unit_stat          WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_authz.authz_org_view_snapshot     WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.org_isolation_membership      WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_assign.assignment                 WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_core.party                        WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.org_unit                      WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.org_code_registry             WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.isolation_unit                WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_org.org_view_definition           WHERE tenant_id = 'T-ASOF-DEMO';
DELETE FROM orgauth_core.tenant                       WHERE tenant_id = 'T-ASOF-DEMO';
```
