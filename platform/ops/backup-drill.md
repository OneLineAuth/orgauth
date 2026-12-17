# 备份恢复演练手册（OrgAuth / PostgreSQL）

**范围**：`orgauth` 库的每日逻辑备份（`pg_dump -Fc`）与恢复演练。**频次**：每月至少 1 次，上线前必做。  
**原则**：只恢复到新库，绝不覆盖生产库；演练必须跑到 `checks/verify.sql` 24 项全 PASS 才算成功。

## 1. 前置条件
- PostgreSQL 客户端版本与服务器一致（默认 `D:\SoftWare\install\PostGreSQL13\bin`）。
- 执行账号具备建库权限（`orgauth_migrator` 或超级用户）；集群内已存在 `orgauth_app / orgauth_sys / orgauth_audit / orgauth_migrator` 角色。
- 目标库与源库在**同一实例、同一集群**（dump 保留了 GRANT，角色缺失会导致恢复失败）。
- 恢复盘可用空间 ≥ 备份文件解压后大小的 3 倍；目标库名使用 `orgauth_restore_<日期>`。

## 2. 演练步骤
1. 记录开始时间 `T0`，并从最近一次成功备份的 `.dump.json` 读取 `created_at` 作为 `T_last`。
2. 执行备份：`$env:PGPASSWORD='***'; pwsh .\platform\ops\backup.ps1`。
3. 确认输出含 `[backup] OK`，且清单中 `size_bytes > 0`、`toc_entries > 0`；记录 `dump_seconds`。
4. 执行恢复：`pwsh .\platform\ops\restore.ps1 -BackupFile <dump> -TargetDatabase orgauth_restore_<日期> -Confirm`。
5. 脚本自动跑 `checks/verify.sql`，必须打印 `verify=24/24 PASS`；记录 `restore` 与 `rto` 秒数。
6. 抽查数据（可选，默认演练库保留）：`psql -d orgauth_restore_<日期> -c "SET app.current_tenant='T-SYSTEM'; SELECT count(*) FROM orgauth_org.org_unit;"`。
7. 记录 `T1`（verify 通过时刻），填写第 4 节表格；抽查后清理：`dropdb -h 127.0.0.1 -U postgres --force orgauth_restore_<日期>`。

## 3. 成功判据
- `pg_dump` 退出码 0；`pg_restore --list` 可读且 TOC 条目 > 0。
- `restore.ps1` 退出码 0，终端明确出现 `verify=24/24 PASS`，无 FAIL 行。
- 24 项覆盖核心表/扩展/索引/RLS/D9 权限/V22 列与索引/V23/V24；任何一项 FAIL 即演练失败。
- 恢复库可查询到与源库同量级的租户、组织、人员数据（抽查即可，不做全量比对）。
- 备份文件大小相对上次偏差 < 30%；超过要解释（数据增长或 dump 截断）。

## 4. 演练记录表
| 日期 | 备份文件 | 大小(MB) | 备份耗时(s) | 恢复+校验(s) | verify | RPO(h) | RTO(min) | 执行人 | 备注 |
|:--|:--|--:|--:|--:|:--|--:|--:|:--|:--|
|  |  |  |  |  | 24/24 PASS |  |  |  |  |
|  |  |  |  |  |  |  |  |  |  |

## 5. RPO / RTO 测量方法
- **RPO = 故障时刻 − T_last**：`T_last` 取最近一次“备份成功且 `pg_restore --list` 校验通过”的时间。每日 02:00 备份 ⇒ 最坏 RPO 24h。
- **RTO = T1 − T0**：从决定恢复到 `verify 24/24 PASS`。脚本输出的 `rto=...s` 即建库+恢复+校验的总耗时。
- 目标：试点 RPO ≤ 24h / RTO ≤ 2h；生产建议 RPO ≤ 15min（需补 WAL 归档）、RTO ≤ 30min。
- 每次演练把实测值填入上表；连续 2 次超阈值必须升级，并排查备份窗口、恢复并行度、磁盘 IO。

## 6. 失败处理
| 现象 | 处理 |
|:--|:--|
| `pg_dump` 非 0 / 文件 0 字节 | 查 `PGPASSWORD`、连接、磁盘与锁等待；删半成品，换时段重跑，并标记当日无有效备份 |
| `pg_restore --list` 失败 | dump 损坏：改用上一份备份；检查传输是否 binary 模式、磁盘是否坏道 |
| 目标库已存在 | 换 `orgauth_restore_<新日期>`；确认是演练库后才可加 `-RecreateRestoreDb` |
| `pg_restore` 报 role 不存在 | 先在集群创建四个角色，再重跑；不要用 `--no-privileges` 绕过，否则 verify 第 12 项会 FAIL |
| verify 有 FAIL | 保留演练库，对比 `checks/verify.sql` 期望值与迁移版本；修复后重新演练 |
| verify 解析不到 24 行 | 确认 `verify.sql` 未被改动、`PGCLIENTENCODING=UTF8`；手工执行一次核对输出 |
| 超时 / 磁盘满 | 终止进程，清理临时库与过期 dump；扩容后重跑，禁止跳过校验直接宣布成功 |
