# OrgAuth存活探活与告警（外部探针）

**为什么必须外部**：进程/虚机整体停机时，应用内自监控连自己的告警都发不出去（本次停机 13h 无人知晓）。探针必须放在**另一台机器/另一个故障域**，主动访问服务与 DB、再把告警发到外部；同机 cron 只能覆盖“进程挂了”，覆盖不了“虚机没了”。

## 1. 探测项与退出码
| 探测项 | 判定 |
|:--|:--|
| org / assign / authz `/health` | HTTP 200 且响应 `status=UP`、`db=UP` |
| PostgreSQL | `SELECT 1` 返回 `1`（psql，带连接与语句超时） |
| verify（可选） | 只 `count(*)` 统计业务表数，默认要求 ≥57，不跑 `checks/verify.sql` 全量 |

每项独立执行、各输出一行；任一 `[FAIL]` 退出码为 1。`--quiet`（Windows `-Quiet`）只在异常时输出。HTTP 依赖 `curl`，DB 探活依赖 `psql`，不用 jq/nc。

## 2. 配置
| 参数 / 环境变量 | 默认 | 说明 |
|:--|:--|:--|
| `--org-url` / `ORGAUTH_ORG_URL` | `http://127.0.0.1:18081` | assign、authz 同理，端口走 `ORGAUTH_*_PORT` |
| `DB_HOST/PORT/NAME/USER/PASSWORD` | `127.0.0.1/5432/orgauth/orgauth_app/空` | 与三个服务共用；也可用 `--db-conn` 传 libpq 连接串 |
| `--timeout` / `ORGAUTH_PROBE_TIMEOUT` | `5` | 同时限制 curl、psql 连接和 SQL 语句 |
| `--verify` / `ORGAUTH_EXPECTED_TABLES` | 关 / `57` | verify 只查表数 |
| `--threshold` / `ORGAUTH_ALERT_THRESHOLD` | `2` | 连续失败达几次才告警 |
| `--state-file` / `ORGAUTH_PROBE_STATE` | 系统状态目录 | 记录失败次数；Linux `/var/lib/orgauth/`，Windows `%ProgramData%\OrgAuth\`，不可写则退回用户目录 |

**告警出口**（都不配则只在日志里记一条“未配置”）：
- `ORGAUTH_ALERT_WEBHOOK`：POST JSON；URL 含 `qyapi.weixin.qq.com`/`wecom` 或 `dingtalk` 时自动发 `{"msgtype":"text","text":{"content":...}}`，其余发 `{"text":...}`；可用 `ORGAUTH_ALERT_FORMAT=text|wecom|dingtalk` 强制。
- `ORGAUTH_ALERT_CMD`：失败时执行任意命令，消息在 `ORGAUTH_ALERT_MESSAGE`、标题在 `ORGAUTH_ALERT_SUBJECT`；Windows 经 `cmd /c`。
- 告警失败只写 stderr 日志，**不改探测退出码**；失败后每 300s（`ORGAUTH_ALERT_RETRY`）重试一次，成功恢复后重新计数。

## 3. 部署方式（三选一）
**Linux cron（最简单，依赖 crond）**：`/etc/cron.d/orgauth-health-probe`，文件须 LF、末尾空行；先 `install -d -o orgauth -g orgauth /var/lib/orgauth /var/log/orgauth && chmod +x /opt/orgauth/ops/health-probe.sh`。
```cron
SHELL=/bin/bash
* * * * * orgauth set -a; . /etc/orgauth/orgauth.env; set +a; ORGAUTH_ALERT_WEBHOOK='https://qyapi.weixin.qq.com/...' ORGAUTH_PROBE_STATE=/var/lib/orgauth/health-probe.state /opt/orgauth/ops/health-probe.sh --quiet >>/var/log/orgauth/health-probe.log 2>&1
```
**Linux systemd timer（推荐，日志进 journal）**：两个文件放 `/etc/systemd/system/`。
```ini
# orgauth-health-probe.service
[Unit]
Description=OrgAuth health probe
After=network-online.target
[Service]
Type=oneshot
User=orgauth
EnvironmentFile=/etc/orgauth/orgauth.env
ExecStart=/opt/orgauth/ops/health-probe.sh --quiet
# orgauth-health-probe.timer
[Unit]
Description=OrgAuth health probe timer
[Timer]
OnCalendar=*-*-* *:*:00
AccuracySec=5s
Unit=orgauth-health-probe.service
[Install]
WantedBy=timers.target
```
启用 `systemctl daemon-reload && systemctl enable --now orgauth-health-probe.timer`，排查 `journalctl -u orgauth-health-probe`。差别：cron 只靠 crond + 重定向日志；timer 由 systemd 管理，有 journald、可加依赖/随机延迟/开机排程。
**Windows 计划任务（`schtasks`）**：先以管理员把 `ORGAUTH_ALERT_WEBHOOK`、`DB_*` 设为**机器级**环境变量，再创建（SYSTEM 继承机器环境）：
```bat
schtasks /Create /TN "OrgAuth Health Probe" /SC MINUTE /MO 1 /RU "SYSTEM" /RL HIGHEST ^
 /TR "powershell.exe -NoProfile -ExecutionPolicy Bypass -File D:\OrgAuth\platform\ops\health-probe.ps1 -Quiet" /F
schtasks /Run /TN "OrgAuth Health Probe"
schtasks /Query /TN "OrgAuth Health Probe" /V /FO LIST
```

## 4. 验证“真的会告警”（必做，不能只看脚本退出码）
1. 监控机上先手动跑一次，确认全 PASS、退出码 0；把阈值临时设 `ORGAUTH_ALERT_THRESHOLD=1`，webhook 换成自己的测试群，或设 `ORGAUTH_ALERT_CMD` 写一条到本地文件。
2. 在应用机**人为停掉 authz**：Linux `systemctl stop orgauth-authz`；Windows `Stop-Service` 对应服务或结束 java 进程。
3. 触发一轮（cron/timer 最多等 1 分钟；手动跑会立即触发）：确认脚本退出码 1、输出含 `[FAIL] authz`，且**告警真的到达**（群消息/本地文件含 host 与失败项）。再等一轮确认同一故障不重复刷屏。
4. 恢复服务，下一轮应全 PASS、退出码 0；状态文件 `failures=0`。把阈值改回 2。
5. 最后做一次“整机失联”演练：在监控机直接停掉目标 VM/拔网线，确认另一台探针仍能在阈值周期内告警——这是本次 13h 事故真正的覆盖点。
