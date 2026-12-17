#!/usr/bin/env bash
set -uo pipefail
echo "=== deploy.log 尾部 ==="
tail -6 /root/deploy.log
echo
echo "=== verify.out 前 10 行 ==="
head -10 /tmp/verify.out 2>&1
echo
echo "=== 表数量 ==="
docker exec orgauth-pg psql -U postgres -d orgauth -tAc \
 "select count(1) from pg_class c join pg_namespace n on n.oid=c.relnamespace \
  where n.nspname like 'orgauth_%' and c.relkind in ('r','p') and not c.relispartition"
echo "=== 迁移文件已执行数（按 info 表 absence 判断，直接看 schema 列表）==="
docker exec orgauth-pg psql -U postgres -d orgauth -tAc \
 "select nspname from pg_namespace where nspname like 'orgauth_%' order by 1"
echo "=== 服务进程 ==="
ps -ef | grep 'jars/orgauth' | grep -v grep | wc -l
