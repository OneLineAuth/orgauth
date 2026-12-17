#!/usr/bin/env bash
# 干净环境重装 + 完整验证
set -uo pipefail
CT=orgauth-pg; DB=orgauth
say(){ printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }

say "1) 重建空库"
docker exec $CT psql -U postgres -c "DROP DATABASE IF EXISTS $DB WITH (FORCE)" >/dev/null 2>&1
docker exec $CT createdb -U postgres $DB
echo "  已重建 $DB"

say "2) 执行 24 个迁移"
n=0
for f in $(ls /root/sql/V*.sql | sort -V); do
  n=$((n+1))
  docker exec -i $CT psql -U postgres -d $DB -v ON_ERROR_STOP=1 -q < "$f" >/dev/null 2>&1 \
    || { echo "  [FAIL] $(basename "$f")"; exit 1; }
done
echo "  $n 个迁移全部成功"

say "3) 结构校验"
docker exec -i $CT psql -U postgres -d $DB < /root/sql/checks/verify.sql > /tmp/v.out 2>&1
echo "  PASS=$(grep -c '| PASS' /tmp/v.out) FAIL=$(grep -c '| FAIL' /tmp/v.out)"

say "4) 初始化演示数据"
docker exec -i $CT psql -U postgres -d $DB -v ON_ERROR_STOP=1 -q < /root/sql/init-demo.sql 2>&1 | tail -3
docker exec $CT psql -U postgres -d $DB -tAc "select 'org=' || count(1) from orgauth_org.org_unit where tenant_id='T-DEMO'"
docker exec $CT psql -U postgres -d $DB -tAc "select 'assignment=' || count(1) from orgauth_assign.assignment where tenant_id='T-DEMO'"

say "5) 启动服务 + 回填 + 冒烟（调用 start-services.sh）"
bash /root/start-services.sh 2>&1 | tail -14

say "6) 最终核对"
docker exec $CT psql -U postgres -d $DB -tAc "select 'snapshot=' || count(1) from orgauth_authz.authz_assignment_snapshot where tenant_id='T-DEMO'"
docker exec $CT psql -U postgres -d $DB -tAc "select 'decisions=' || count(1) from orgauth_authz.authz_decision_log"
docker exec $CT psql -U postgres -d $DB -tAc "select 'last=' || decision || ' path=' || coalesce(decision_path,'null') from orgauth_authz.authz_decision_log order by created_at desc limit 1"
