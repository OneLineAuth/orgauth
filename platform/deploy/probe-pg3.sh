#!/usr/bin/env bash
set -uo pipefail
echo "=== 各镜像 pgdg yum 16/el7 ==="
for h in \
  "https://mirrors.cloud.tencent.com/postgresql" \
  "https://mirrors.huaweicloud.com/postgresql" \
  "https://mirrors.ustc.edu.cn/postgresql" \
  "https://mirrors.aliyun.com/postgresql" \
  "http://download.postgresql.org" ; do
  u="$h/repos/yum/16/redhat/rhel-7-x86_64/repodata/repomd.xml"
  c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 12 "$u" || echo 000)
  echo "$c  $h"
done

echo "=== docker 状态 ==="
if command -v docker >/dev/null 2>&1; then
  docker version --format '{{.Server.Version}}' 2>&1 | head -1
  docker images --format '{{.Repository}}:{{.Tag}}' 2>&1 | head -5
else
  echo "无 docker"
fi

echo "=== 系统是否有 libpq / 编译工具 ==="
rpm -q readline-devel gcc make 2>&1 | head -4
