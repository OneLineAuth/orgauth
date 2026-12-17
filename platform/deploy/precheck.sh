#!/usr/bin/env bash
# OrgAuth · VM 环境自检（部署前）
# 用法：bash precheck.sh
# 目的：一次性回答"这台机器能不能装OrgAuth"，输出尽量短、可直接贴回。
set -uo pipefail

line() { printf '%s\n' "----------------------------------------"; }
ok()   { printf '[OK]   %s\n' "$1"; }
warn() { printf '[WARN] %s\n' "$1"; }
bad()  { printf '[BAD]  %s\n' "$1"; }

line; echo "1) 系统"
if [ -f /etc/os-release ]; then . /etc/os-release; echo "  ${PRETTY_NAME:-unknown}  $(uname -m)"; else echo "  非标准 Linux"; fi
echo "  内核: $(uname -r)"
echo "  CPU: $(nproc) 核"
echo "  内存: $(free -h 2>/dev/null | awk '/^Mem:/{print $2}')"
echo "  磁盘(/): $(df -h / | awk 'NR==2{print $2" 可用 "$4}')"

line; echo "2) 依赖"
if command -v java >/dev/null 2>&1; then
  jv=$(java -version 2>&1 | head -1)
  case "$jv" in *'"17'*) ok "JDK: $jv";; *) warn "JDK 版本非 17: $jv";; esac
else bad "未安装 JDK 17"; fi

if command -v psql >/dev/null 2>&1; then
  pv=$(psql --version | awk '{print $3}')
  case "$pv" in 16*) ok "PostgreSQL: $pv";; *) warn "PostgreSQL 版本为 $pv（要求 16）";; esac
else bad "未安装 PostgreSQL 16"; fi

if systemctl list-units --type=service --all 2>/dev/null | grep -q postgresql; then
  ok "检测到 postgresql 服务"
else
  warn "未检测到 postgresql systemd 服务"
fi

line; echo "3) 端口占用（应为空）"
for p in 5432 18081 18083 18084 15173; do
  if command -v ss >/dev/null 2>&1 && ss -lnt 2>/dev/null | awk '{print $4}' | grep -q ":$p\$"; then
    bad "端口 $p 已被占用"
  else
    ok "端口 $p 空闲"
  fi
done

line; echo "4) 网络与包源"
if command -v curl >/dev/null 2>&1; then
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 https://repo.maven.apache.org/ 2>/dev/null || echo 000)
  [ "$code" != "000" ] && ok "可访问 Maven 中央库 (HTTP $code)" || warn "无法访问 Maven 中央库（离线环境需自备依赖）"
else
  warn "无 curl，跳过网络检查"
fi

line; echo "5) 系统参数（PostgreSQL 建议）"
echo "  fs.file-max: $(cat /proc/sys/fs/file-max)"
echo "  vm.swappiness: $(cat /proc/sys/vm/swappiness)"
echo "  shmmax: $(cat /proc/sys/kernel/shmmax 2>/dev/null || echo n/a)"

line; echo "结论"
echo "  把以上输出整段贴回给产品负责人即可。"
echo "  若 BAD 项涉及端口或依赖，请先处理再部署。"
