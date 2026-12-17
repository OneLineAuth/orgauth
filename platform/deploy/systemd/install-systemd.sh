#!/bin/bash
# =============================================================================
# OrgAuth · systemd 单元安装（可选，但生产建议）
#
# 用途：让三个后端服务随机器启动自动拉起，并在崩溃时自动重启。
#       不装也能用 scripts/start.sh 手工启动，但**重启后不会自动恢复**。
#
# 用法：
#   sudo bash systemd/install-systemd.sh [--user orgauth|root] [--java /opt/jdk17/bin/java]
#
# 说明：
#   · 本脚本会按实际环境改写 ExecStart 里的 java 路径与运行用户；
#   · 依赖 EnvironmentFile=/etc/orgauth/orgauth.env（先按部署手册生成）；
#   · 同机 PostgreSQL 需先 `systemctl enable --now postgresql-XX`。
# =============================================================================
set -euo pipefail

RUN_USER="root"
JAVA_BIN=""
ENV_FILE="/etc/orgauth/orgauth.env"
APP_DIR="/opt/orgauth"
UNIT_DIR="/etc/systemd/system"

while [ $# -gt 0 ]; do
  case "$1" in
    --user) RUN_USER="$2"; shift 2 ;;
    --java) JAVA_BIN="$2"; shift 2 ;;
    --env)  ENV_FILE="$2"; shift 2 ;;
    --app)  APP_DIR="$2"; shift 2 ;;
    *) echo "未知参数：$1"; exit 2 ;;
  esac
done

[ -f "$ENV_FILE" ] || { echo "[FAIL] 找不到 $ENV_FILE，请先按部署手册生成配置"; exit 1; }

if [ -z "$JAVA_BIN" ]; then
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then JAVA_BIN="$JAVA_HOME/bin/java"
  elif command -v java >/dev/null 2>&1; then JAVA_BIN="$(command -v java)"
  elif [ -x /opt/jdk17/bin/java ]; then JAVA_BIN=/opt/jdk17/bin/java
  else echo "[FAIL] 找不到 java，请用 --java 指定"; exit 1; fi
fi

echo "[info] java     = $JAVA_BIN"
echo "[info] 运行用户 = $RUN_USER"
echo "[info] 配置     = $ENV_FILE"
echo "[info] 程序目录 = $APP_DIR"

SRC_DIR="$(cd "$(dirname "$0")" && pwd)"

for name in org assign authz; do
  src="$SRC_DIR/orgauth-$name.service"
  [ -f "$src" ] || { echo "[WARN] 缺少 $src，跳过 $name"; continue; }
  tmp="$(mktemp)"
  sed -e "s#^User=.*#User=$RUN_USER#" \
      -e "s#^Group=.*#Group=$RUN_USER#" \
      -e "s#^EnvironmentFile=.*#EnvironmentFile=$ENV_FILE#" \
      -e "s#^WorkingDirectory=.*#WorkingDirectory=$APP_DIR#" \
      -e "s#^ExecStart=.*#ExecStart=$JAVA_BIN \$JAVA_OPTS -jar $APP_DIR/app/orgauth-$name.jar#" \
      "$src" > "$tmp"
  install -m 644 "$tmp" "$UNIT_DIR/orgauth-$name.service"
  rm -f "$tmp"
  echo "[ok] 写入 $UNIT_DIR/orgauth-$name.service"
done

systemctl daemon-reload
for name in org assign authz; do
  systemctl enable "orgauth-$name.service" >/dev/null 2>&1 || true
done
echo "[ok] 已设置开机自启（org / assign / authz）"
echo
echo "启动：systemctl start orgauth-org orgauth-assign orgauth-authz"
echo "状态：systemctl status orgauth-authz --no-pager"
echo "日志：journalctl -u orgauth-authz -f"
echo
echo "注意：如果用 systemd 托管，就**不要**再用 scripts/start.sh 启动，"
echo "      否则同一端口会被两个进程抢，表现为随机 502。"
