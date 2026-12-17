#!/usr/bin/env bash
# 列出各镜像站 PG16 对 el7 的实际可用路径
set -uo pipefail
bases=(
 "http://mirrors.aliyun.com/postgresql/repos/yum/16/redhat/"
 "https://mirrors.tuna.tsinghua.edu.cn/postgresql/repos/yum/16/redhat/"
)
for b in "${bases[@]}"; do
  echo "=== $b"
  curl -s --max-time 20 "$b" | grep -oE 'href="[^"?]+"' | sed 's/href=//' | head -12
done

echo "=== 直接试 el7 各版本 ==="
for v in 16 15 14; do
  for p in rhel-7-x86_64 rhel-7.9-x86_64; do
    u="https://mirrors.tuna.tsinghua.edu.cn/postgresql/repos/yum/${v}/redhat/${p}/repodata/repomd.xml"
    c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 12 "$u" || echo 000)
    echo "$c  PG${v}/${p}"
  done
done
