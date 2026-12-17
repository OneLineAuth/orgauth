#!/usr/bin/env bash
# =============================================================================
# OrgAuth · CentOS 7 部署（适配当前环境：无 pgdg 源，但有 docker + 内网镜像）
#   PG16  → docker 容器（镜像 hub.supermap.com/public/postgres:16）
#   JRE17 → 清华 Adoptium 镜像
#   服务  → 宿主机 java -jar
#
# 迁移统一交给 sql/run-all.sh（与 Windows run-all.ps1 语义一致）：
# DDL + orgauth_core.schema_migration 台账 + verify 一处完成。
# 不要再自己写 psql 循环——那样台账为空，db-inventory 会判库"落后"。
# =============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DB_NAME="${DB_NAME:-orgauth}"
DB_PASS="${DB_PASS:?请显式传入 DB_PASS（不要使用示例口令）}"
PG_IMAGE="hub.supermap.com/public/postgres:16"
PG_CT="orgauth-pg"
JRE_DIR="/opt/jre17"
JRE_URL="https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jre/x64/linux/OpenJDK17U-jre_x64_linux_hotspot_17.0.21_9.tar.gz"
RUN_DIR="/opt/orgauth"; LOG_DIR="$RUN_DIR/logs"
ORG_PORT=18081; ASSIGN_PORT=18083; AUTHZ_PORT=18084

say(){ printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
die(){ printf '\n\033[1;31m[FAIL] %s\033[0m\n' "$*" >&2; exit 1; }
[ "$(id -u)" -eq 0 ] || die "请用 root 执行"
[ -f "$HERE/sql/run-all.sh" ] || die "部署包不完整：缺少 sql/run-all.sh（迁移必须经运行器写台账）"

# ---------------------------------------------------------------------------
say "1/6 启动 PostgreSQL 16 容器"
if docker ps --format '{{.Names}}' | grep -q "^${PG_CT}$"; then
  echo "  容器已在运行"
else
  docker rm -f "$PG_CT" >/dev/null 2>&1 || true
  docker run -d --name "$PG_CT" \
    -e POSTGRES_PASSWORD="$DB_PASS" \
    -e POSTGRES_DB="$DB_NAME" \
    -p 127.0.0.1:15432:5432 \
    -v "$RUN_DIR/pgdata:/var/lib/postgresql/data" \
    "$PG_IMAGE" >/dev/null || die "PostgreSQL 容器启动失败"
fi
echo "  等待就绪"
for i in $(seq 1 30); do
  docker exec "$PG_CT" pg_isready -U postgres >/dev/null 2>&1 && break
  sleep 2
done
docker exec "$PG_CT" pg_isready -U postgres >/dev/null 2>&1 || die "PostgreSQL 未就绪"
docker exec "$PG_CT" psql -U postgres -tAc "select version()" | head -1

# ---------------------------------------------------------------------------
say "2/6 准备 JRE 17"
if [ -x "$JRE_DIR/bin/java" ]; then
  echo "  已存在：$("$JRE_DIR/bin/java" -version 2>&1 | head -1)"
else
  mkdir -p "$JRE_DIR"
  echo "  下载 $JRE_URL"
  curl -fsSL --max-time 300 "$JRE_URL" -o /tmp/jre17.tar.gz || die "JRE 下载失败"
  tar xzf /tmp/jre17.tar.gz -C "$JRE_DIR" --strip-components=1 || die "JRE 解压失败"
  rm -f /tmp/jre17.tar.gz
  "$JRE_DIR/bin/java" -version 2>&1 | head -1
fi

# ---------------------------------------------------------------------------
say "3/6 执行迁移（sql/run-all.sh：DDL + 台账 + verify）"
docker exec "$PG_CT" psql -U postgres -tAc "SELECT 1 FROM pg_database WHERE datname='$DB_NAME'" | grep -q 1 \
  || docker exec "$PG_CT" createdb -U postgres "$DB_NAME"

# 本环境的 PG 在容器里，而 run-all.sh 需要在本机路径上执行 SQL 文件。
# 用一个 psql 包装脚本把调用转成 docker exec：
#   · -h/-p 是宿主机端口映射，容器内不可达 → 丢弃，改走容器内本地连接；
#   · -f <file> 的文件在宿主机 → 改由 stdin 喂给容器内的 psql；
#   · -U/-d/-c/-v/-t/-A/-q/-X 原样透传。
PSQL_WRAPPER="$(mktemp /tmp/orgauth-psql-XXXXXX.sh)" || die "无法创建 psql 包装脚本"
cat > "$PSQL_WRAPPER" <<'EOS'
#!/usr/bin/env bash
set -u
args=(); infile=''; expect_file=0; skip=0
for a in "$@"; do
  if [ "$expect_file" = 1 ]; then infile="$a"; expect_file=0; continue; fi
  if [ "$skip" = 1 ]; then skip=0; continue; fi
  case "$a" in
    -h|--host|-p|--port) skip=1 ;;
    -h[0-9]*|-p[0-9]*) ;;
    -f|--file) expect_file=1 ;;
    *) args+=( "$a" ) ;;
  esac
done
if [ -n "$infile" ]; then
  exec docker exec -i "$PG_CT" psql ${args[@]+"${args[@]}"} < "$infile"
fi
exec docker exec -i "$PG_CT" psql ${args[@]+"${args[@]}"}
EOS
chmod +x "$PSQL_WRAPPER"
export PG_CT

# 迁移只走 run-all.sh：失败即停（失败文件名由运行器打印），并写入迁移台账。
mig_rc=0
bash "$HERE/sql/run-all.sh" \
  --host 127.0.0.1 --port 15432 --db "$DB_NAME" \
  --user postgres --password "$DB_PASS" --psql "$PSQL_WRAPPER" || mig_rc=$?
rm -f "$PSQL_WRAPPER"
[ "$mig_rc" -eq 0 ] || die "迁移/验收失败（run-all.sh exit $mig_rc）：2=迁移失败 3=台账落后 4=结构校验 FAIL"

# ---------------------------------------------------------------------------
say "4/6 写入运行配置"
mkdir -p "$RUN_DIR" "$LOG_DIR"
TOKEN=$(head -c 24 /dev/urandom | base64 | tr -d '=+/')
cat > "$RUN_DIR/orgauth.env" <<EOF
ORGAUTH_ADMIN_AUTH_MODE=local
ORGAUTH_LOCAL_ADMIN_USERNAME=admin
ORGAUTH_LOCAL_ADMIN_PASSWORD=$DB_PASS
ORGAUTH_ADMIN_TOKEN_SECRET=$TOKEN
ORGAUTH_LOCAL_ADMIN_TENANT=T-DEMO
ORGAUTH_LOCAL_ADMIN_PARTY=P-DEMO-001
ORGAUTH_INTERNAL_TOKEN=$TOKEN
ORGAUTH_CHECK_REQUIRE_API_KEY=false
EOF
chmod 600 "$RUN_DIR/orgauth.env"
set -a; . "$RUN_DIR/orgauth.env"; set +a

# ---------------------------------------------------------------------------
say "5/6 启动三个服务"
start_svc(){
  local name=$1 port=$2 jar=$3
  nohup "$JRE_DIR/bin/java" -jar "$HERE/jars/$jar" \
    --spring.profiles.active=local \
    --spring.datasource.url="jdbc:postgresql://127.0.0.1:15432/$DB_NAME" \
    --spring.datasource.username=postgres \
    --spring.datasource.password="$DB_PASS" \
    --server.port="$port" \
    > "$LOG_DIR/$name.log" 2>&1 &
  echo $! > "$RUN_DIR/$name.pid"
  echo "  $name pid=$(cat "$RUN_DIR/$name.pid") port=$port"
}
start_svc orgauth-org    $ORG_PORT    orgauth-org-1.0.0-SNAPSHOT.jar
start_svc orgauth-assign $ASSIGN_PORT orgauth-assign-1.0.0-SNAPSHOT.jar
start_svc orgauth-authz  $AUTHZ_PORT  orgauth-authz-1.0.0-SNAPSHOT.jar

echo "  等待端口"
for i in $(seq 1 60); do
  up=0
  for p in $ORG_PORT $ASSIGN_PORT $AUTHZ_PORT; do
    (echo > /dev/tcp/127.0.0.1/$p) >/dev/null 2>&1 && up=$((up+1))
  done
  [ "$up" -eq 3 ] && break
  sleep 2
done
for p in $ORG_PORT $ASSIGN_PORT $AUTHZ_PORT; do
  if (echo > /dev/tcp/127.0.0.1/$p) >/dev/null 2>&1; then echo "  [UP]   $p"; else
    echo "  [DOWN] $p"; tail -25 "$LOG_DIR"/orgauth-*.log; die "服务未就绪"
  fi
done

# ---------------------------------------------------------------------------
say "6/6 冒烟验证"
for p in $ORG_PORT $ASSIGN_PORT $AUTHZ_PORT; do
  code=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$p/health" || echo 000)
  echo "  /health@$p -> $code"
  [ "$code" = "200" ] || die "健康检查失败 $p"
done

LOGIN=$(curl -s -X POST "http://127.0.0.1:$AUTHZ_PORT/api/v1/auth/login" \
  -H 'Content-Type: application/json' -d "{\"username\":\"admin\",\"password\":\"$DB_PASS\"}")
echo "  login -> $(echo "$LOGIN" | head -c 120)"
echo "$LOGIN" | grep -q '"code":"OK"' || die "登录失败"
AT=$(echo "$LOGIN" | sed -n 's/.*"access_token":"\([^"]*\)".*/\1/p')
[ -n "$AT" ] || die "未取到 token"

CHK=$(curl -s -X POST "http://127.0.0.1:$AUTHZ_PORT/api/v1/check" \
  -H "Authorization: Bearer $AT" -H 'Content-Type: application/json' \
  -d '{"action":"org:read","resource":{"type":"org","id":"OU-DEMO-1","context_attributes":{"org_id":"OU-DEMO-1"}}}')
echo "  check -> $(echo "$CHK" | head -c 220)"
echo "$CHK" | grep -q '"decision"' || die "/check 未返回 decision"

say "部署成功"
cat <<EOF
  PostgreSQL 16 : docker 容器 $PG_CT（127.0.0.1:15432，数据在 $RUN_DIR/pgdata）
  JRE 17        : $JRE_DIR
  服务端口      : org=$ORG_PORT assign=$ASSIGN_PORT authz=$AUTHZ_PORT
  日志          : $LOG_DIR
  账号          : admin / $DB_PASS
  停止          : kill \$(cat $RUN_DIR/*.pid); docker stop $PG_CT
EOF
