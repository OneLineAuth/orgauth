#!/usr/bin/env bash
set -uo pipefail
echo "=== yum 里有没有 JDK17 ==="
yum -q list available 'java-17*' 2>/dev/null | tail -5
echo "=== 试 Adoptium 镜像 ==="
for u in \
 "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jre/x64/linux/" \
 "https://mirrors.ustc.edu.cn/adoptium/17/jre/x64/linux/" ; do
  c=$(curl -s -o /dev/null -w '%{http_code}' --max-time 12 "$u" || echo 000)
  echo "$c  $u"
done
echo "=== 内网仓库里的候选镜像 ==="
for img in postgres:16 openjdk:17 eclipse-temurin:17-jre temurin:17-jre; do
  timeout 20 docker manifest inspect "$img" >/dev/null 2>&1 && echo "OK   $img" || echo "NO   $img"
done
echo "=== 已有镜像 ==="
docker images --format '{{.Repository}}:{{.Tag}} {{.Size}}' | head -8
