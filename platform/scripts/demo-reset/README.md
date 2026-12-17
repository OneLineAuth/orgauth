# 演示环境每日重置 · 安装说明

> 目标：演示环境每天凌晨自动恢复到干净基线，避免演示数据被改乱后无法复现。
> 重置动作由 [`platform/sql/demo-reset.sql`](../../sql/demo-reset.sql) 提供；本目录存放演示
> 环境重置的安装与运维说明。

## 1. 前置条件

- 已按 [`platform/deploy/README.md`](../../deploy/README.md) 完成部署；
- `demo-reset.sql`、`demo-seed-rbac.sql`、`demo-seed-console-perms.sql` 已随部署包放到
  `/opt/orgauth/sql/`（`demo-reset.sql` 用 `\ir` 引用同目录种子脚本，可从任意工作目录执行）；
- 部署机有 `psql`，并能用 `/etc/orgauth/orgauth.env` 中的 `DB_*` 连上库。

`demo-reset.sql` 只清理/重建 `T-DEMO` 租户的数据，不碰其他租户。

## 2. 启用重置时，必须同时设置演示提示

重置会**每天凌晨 03:00 清掉使用者录入的数据**。启用重置时，请同时设置该变量
（`ORGAUTH_BRAND_DEMO_NOTICE`）。在 `/etc/orgauth/orgauth.env` 中配置（变量默认空，
不设置则登录页不显示任何提示）：

```bash
ORGAUTH_BRAND_DEMO_NOTICE="演示环境：数据每天 03:00 自动重置，请勿录入真实数据。"
```

- 登录页会在登录卡片上方显示一条**不可关闭的 warning 提示**，文案完全取自该变量；
- 修改后重启三个服务（`systemctl restart orgauth-org orgauth-assign orgauth-authz`）生效；
- **生产环境不要设置该变量**（留空即不显示，这是默认行为）。

## 3. 安装每日 03:00 定时任务

推荐用 cron 调用一个包装脚本，避免把口令写进 crontab：

```bash
# /opt/orgauth/scripts/demo-reset.sh
#!/usr/bin/env bash
set -euo pipefail
set -a
. /etc/orgauth/orgauth.env
set +a
export PGPASSWORD="$DB_PASSWORD"
cd /opt/orgauth/sql
psql -v ON_ERROR_STOP=1 \
  -h "${DB_HOST:-127.0.0.1}" -p "${DB_PORT:-5432}" \
  -U "${DB_USER:-orgauth_app}" -d "${DB_NAME:-orgauth}" \
  -f demo-reset.sql
```

```bash
sudo chmod 750 /opt/orgauth/scripts/demo-reset.sh
sudo chown root:orgauth /opt/orgauth/scripts/demo-reset.sh
sudo install -d -o orgauth -g orgauth /var/log/orgauth
```

```cron
# /etc/cron.d/orgauth-demo-reset（LF、末尾空行）
SHELL=/bin/bash
PATH=/usr/local/sbin:/usr/local/bin:/sbin:/bin:/usr/sbin:/usr/bin
0 3 * * * root /opt/orgauth/scripts/demo-reset.sh >> /var/log/orgauth/demo-reset.log 2>&1
```

## 4. 验证

1. 手动执行一次 `/opt/orgauth/scripts/demo-reset.sh`，退出码应为 0，日志末行包含
   `[demo-reset] 完成`；
2. 打开登录页，确认卡片上方出现配置的提示文案；
3. 等待或临时把 cron 改成下一分钟，确认日志按日追加、无报错。
