#!/usr/bin/env bash
# 探测可用的 PostgreSQL 16 仓库（CentOS 7 / x86_64）
set -uo pipefail
urls=(
 "http://mirrors.aliyun.com/postgresql/repos/yum/16/redhat/rhel-7-x86_64/repodata/repomd.xml"
 "https://mirrors.tuna.tsinghua.edu.cn/postgresql/repos/yum/16/redhat/rhel-7-x86_64/repodata/repomd.xml"
 "https://mirrors.tuna.tsinghua.edu.cn/postgresql/repos/yum/15/redhat/rhel-7-x86_64/repodata/repomd.xml"
 "https://download.postgresql.org/pub/repos/yum/16/redhat/rhel-7-x86_64/repodata/repomd.xml"
)
for u in "${urls[@]}"; do
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 20 "$u" || echo 000)
  echo "$code  $u"
done
echo "--- 阿里云收录的 PG 版本目录 ---"
curl -s --max-time 20 "http://mirrors.aliyun.com/postgresql/repos/yum/" | grep -oE 'href="[0-9]+[^"]*/"' | head -10
