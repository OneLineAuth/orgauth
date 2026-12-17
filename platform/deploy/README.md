# OrgAuth 平台 · 部署手册（裸机 / 虚机，v1.1）

> **本文件是唯一权威的部署手册。**
> 历史上曾有三份并行（本文件、包内 `docs/deployment-manual_v1.0.md`、外部拷贝），
> 导致各自漏掉不同步骤（建库 / smoke 账号）。v1.1 起只保留这一份。

## 0. 建库第 0 步（FORCE RLS，必须先由超级用户做）

> 不先做这一步，`run-all` 由 migrator 执行时 V11/V45 在 FORCE RLS 下会静默 0 行。

```sql
-- 迁移角色（owner）。故意 NOBYPASSRLS：FORCE RLS 设计，回填靠 SET ROLE orgauth_sys
CREATE ROLE orgauth_migrator LOGIN PASSWORD '<migrator-password>' CREATEDB;

CREATE ROLE orgauth_app   LOGIN PASSWORD '<app-password>';
CREATE ROLE orgauth_sys   LOGIN PASSWORD '<sys-password>';
CREATE ROLE orgauth_audit LOGIN PASSWORD '<audit-password>';
ALTER ROLE orgauth_sys   BYPASSRLS;
ALTER ROLE orgauth_audit BYPASSRLS;
GRANT orgauth_sys TO orgauth_migrator;   -- V11/V45 回填切角色
GRANT orgauth_app TO orgauth_migrator;   -- verify 105 切角色

CREATE DATABASE orgauth OWNER orgauth_migrator ENCODING 'UTF8' TEMPLATE template0;
```

`run-all` 后：grep `WARNING.*BYPASSRLS` 必须 0 命中；`verify.sql` 的 107 必须 PASS。


> 适用：干净 Linux 服务器（x86_64，CentOS 7+/Ubuntu 22.04+），**不使用 docker/helm**。
> 形态：PostgreSQL 13 / 14 / 16（已验 13、14、16）单库 + 3 个 Spring Boot 服务（org/assign/authz）+ 静态前端。首次安装约 40 分钟。
> 目录约定：本包放 `/opt/orgauth/deploy`，jar 在 `/opt/orgauth/app`，SQL 在 `/opt/orgauth/sql`，
> 日志/pid 在 `/opt/orgauth/{logs,run}`，前端在 `/opt/orgauth/web`，配置在 `/etc/orgauth/orgauth.env`。

## 1. 前置条件

- **JDK 17**（必须 17；8/11/21 未验证）与 **PostgreSQL 13 / 14 / 16（已验 13、14、16）**。`psql --version` 应为 13/14/16；**Node 20** 仅构建前端时用，运行期不需要
- **CentOS 7 注意**：系统已 EOL，PGDG 官方源与国内镜像都没有 el7 的 PG16 包；现场用阿里云镜像装 **PG14** 已完整验证（45 个迁移、verify 108 项、三服务、nginx、四条授权判定全 PASS）。13 已停维，仅兼容存量。
- 端口：18081 org / 18083 assign / 18084 authz / 5432 PG（仅内网）/ 80+443 前端与网关；15173 仅 vite 预览。**后端只监听 127.0.0.1**（`start.sh` 默认导出 `SERVER_ADDRESS=127.0.0.1`），对外只经 nginx
- 资源：**4 vCPU / 8 GB 内存**起（3 个 JVM 各 1 GB 堆 + PG `shared_buffers` 2 GB）；**磁盘 50 GB**（日志与备份独立盘）；`/tmp` ≥ 2 GB
- 依赖命令：`bash curl psql openssl ss unzip`，以及 **`postgresqlXX-contrib`**（`ltree` 扩展必需，XX=13/14/16）；建议 systemd（本包提供 unit），也可用 `start.sh`；系统账号 `useradd -r -s /sbin/nologin orgauth`，目录 `install -d -o orgauth -g orgauth /opt/orgauth/{app,sql,logs,run,web}`


### 1.1 Ubuntu 22.04 / 24.04 差异

| 项 | CentOS 7 | Ubuntu 22.04 / 24.04 |
|:--|:--|:--|
| 装包 | `yum install postgresql14-server postgresql14-contrib` | `apt install postgresql postgresql-contrib`（无 `postgresql16-contrib` 这个包名） |
| 服务名 | `postgresql-14` | `postgresql` |
| 防火墙 | `firewalld` | `ufw` |
| SELinux | 有 | 无 |
| Nginx 默认站 | 无 | 先 `rm -f /etc/nginx/sites-enabled/default` |
## 2. 部署步骤
### 2.1 建库与迁移（V1..V45，以 `sql/` 实际 `V*.sql` 数量为准，走 `run-all.sh`）
```bash
# ① 角色与库已由 §0 建好（唯一入口，勿在此重复 CREATE ROLE）
# ② 把 platform/sql/ 整目录（含 checks/ 与 run-all.sh）拷到 /opt/orgauth/sql
cd /opt/orgauth/sql
chmod +x run-all.sh
# ③ 迁移只走运行器：按 sort -V 执行全部 V*.sql，每个文件成功后写
#    orgauth_core.schema_migration 台账，末尾做孤儿检查 + verify 验收。
PGPASSWORD='迁移口令' ./run-all.sh \
  --host 127.0.0.1 --port 5432 --db orgauth --user orgauth_migrator
# 退出码：0 成功 / 2 迁移失败 / 3 台账落后 / 4 verify 有 FAIL
# ④ 应用账号已在 §0 建好（LOGIN + 口令）；V7 只补 NOLOGIN 角色，勿在此改口令
```
**不要**再手写 `for f in V*.sql; do psql -f "$f"; done`：那样不写台账，`db-inventory`
会把库判成"落后"。不要用 Flyway 建库：
jar 内只打包到 V16，且 psql 建库后没有 `flyway_schema_history`，两种迁移方式不能混用。

### 2.2 配置环境变量
```bash
sudo mkdir -p /etc/orgauth && sudo cp env.example /etc/orgauth/orgauth.env
sudo chown root:orgauth /etc/orgauth/orgauth.env && sudo chmod 640 /etc/orgauth/orgauth.env
sudo vi /etc/orgauth/orgauth.env      # 填 DB_*、认证模式与密钥；UTF-8 + LF + 无 BOM
chmod +x start.sh smoke.sh            # 在 /opt/orgauth/deploy 下执行
# zip 解压后脚本无执行位（Windows 打包不保留 unix mode）：sudo chmod +x /opt/orgauth/scripts/*.sh
```
**`ADMIN_DB_USER` / `ADMIN_DB_PASSWORD` 也必须填**（`env.example` 默认为空，Ubuntu 用 scram 认证时空口令连不上）：
smoke 第 4 步用这对凭据执行 `verify.sql`，因为 105–107 要做 `SET ROLE`，`orgauth_app` 无权切到 `orgauth_migrator`。

```bash
ADMIN_DB_USER="orgauth_migrator"
ADMIN_DB_PASSWORD="<migrator 口令，即 §0 设的那个>"
```

三个服务共用这一份；**`DB_USER` 必须显式设为 `orgauth_app`**（应用默认值是 `orgauth_core/org/assign/authz`，生产库不存在）。
`start.sh` 会由 `DB_*` 显式导出 `SPRING_DATASOURCE_URL/USERNAME/PASSWORD`；`application-local.yml` 已不再写死任何账号/口令，
本机开发必须通过环境变量（或 `start-all.ps1` 从 `DB_*` 拼装）传入。

### 2.3 启三服务（任选其一）
```bash
# 方式 A：在仓库根目录执行（把 jar 拷成固定名），再启动；起 assign→org→authz 并轮询 /health
for s in org assign authz; do sudo cp platform/backend/orgauth-$s/target/orgauth-$s-*.jar \
  /opt/orgauth/app/orgauth-$s.jar; done
cd /opt/orgauth/deploy && sudo -u orgauth ./start.sh
# 方式 B：systemd（生产）
sudo cp systemd/orgauth-*.service /etc/systemd/system/ && sudo systemctl daemon-reload
sudo systemctl enable --now orgauth-assign orgauth-org orgauth-authz
journalctl -u orgauth-authz -f
```
systemd 的 `ExecStart=/usr/bin/java` 假设 java 在 PATH 默认位置；如装在别处（如 `/opt/jdk17/bin/java`
或 `/usr/lib/jvm/.../bin/java`）请改 unit，或设置 `JAVA_BIN` / `JAVA_HOME`（`start.sh` 会按
`JAVA_BIN` → `JAVA_HOME/bin/java` → PATH → `/opt/jdk*`、`/usr/lib/jvm/*` 顺序自动探测）。
生产用 systemd 时，`EnvironmentFile` 里务必带 `SERVER_ADDRESS="127.0.0.1"`（`env.example` 已带）。

### 2.4 前端（构建机产出 dist，服务器只托管）
```bash
# 构建机（Node 20）：cd platform/frontend
npm ci && VITE_PUBLIC_PATH=/ npm run build    # 产物 frontend/dist/；无需 VITE_AUTH_MODE
# 服务器：把 dist/ 拷到 /opt/orgauth/web，Nginx root 指向该目录
```
Ubuntu 先 `rm -f /etc/nginx/sites-enabled/default`（否则 80 端口是默认欢迎页）；Nginx 需 `root /opt/orgauth/web; try_files $uri $uri/ /index.html;`（history 路由），并把 `/api/` 按 `platform/frontend/vite.config.ts` 的前缀表反代：`check/roles/auth/identity-links/deny-rules/insights/resources`→authz，`assignments/persons`→assign，其余→org。**漏一条表现为 500 而不是 404**。
### 2.5 冒烟（必做，失败即停）

> **空库口径**：还没灌演示数据、也没回填快照时，`/check` 会返回 `TS-AUTHZ-1005`。
> `smoke.sh` 第 3 步把「HTTP 200 + 返回了判定字段（含 1005）」判为 PASS —— 证明引擎可用；
> 真正的 ALLOW/DENY 断言在 §2.6 回填之后才能做。
> `smoke.sh` 第 4 步用 `ADMIN_DB_USER`（默认 `orgauth_migrator`）执行 `verify.sql`：
> 105–107 三条要做 `SET ROLE`，`orgauth_app` 无权切到 migrator，用 `DB_USER` 必然 permission denied。
```bash
cd /opt/orgauth/deploy && sudo -u orgauth ./smoke.sh    # 期望 3×health + 认证 + /check + verify.sql 全 PASS，退出码 0
```

### 2.6 演示数据与快照初始化（必做；失败则 `/check` 恒 `TS-AUTHZ-1005`、冒烟必失败）
干净库只有表结构，`/check` 会因无任职/无快照返回 `TS-AUTHZ-1005`。按下面两步生成可演示数据：
```bash
# ① 最小演示数据（幂等，可重复执行）：T-DEMO + 3 视图 + 3 组织 + 法人/人员/任职 + 2 角色/权限
psql -v ON_ERROR_STOP=1 -h 127.0.0.1 -U orgauth_migrator -d orgauth -f /opt/orgauth/sql/init-demo.sql
# ② 回填权限快照（不写快照则 /check 恒 1005）；start-services.sh 已自动调用一次，手工重跑用：
#    TS=$(date +%s); P=/internal/v1/authz/snapshot/backfill
#    SIG=$(printf '%s\nT-DEMO\n%s' "$TS" "$P" | openssl dgst -sha256 -hmac "$ORGAUTH_INTERNAL_TOKEN" -binary | base64 -w0)
#    curl -sS -X POST "http://127.0.0.1:18084$P?tenant_id=T-DEMO" -H "X-Internal-Timestamp: $TS" \
#      -H "X-Internal-Token: $SIG" -H "X-Tenant-Id: T-DEMO"
```
`init-demo.sql` 自洽：会在建租户后幂等补建 T-DEMO 的 ROOT 隔离单元、并在末尾回填隔离归属快照
（`authz_org_isolation_snapshot`），**不需要**先单独跑 `ops/ensure-tenant-root.sql`；但它仍
**不写** `authz_assignment_snapshot`（派生表），所以第 ② 步不能省。

### 2.7 租户开通（新建租户必做）

ADR-015 / V26 起，`org_unit` 的 BEFORE INSERT 触发器要求租户已有 ROOT 隔离单元，否则按
fail-closed 拒绝插入组织节点。新建租户后、建任何组织之前，先补 ROOT（幂等，已存在则跳过）：

```bash
psql -v ON_ERROR_STOP=1 -h 127.0.0.1 -U orgauth_migrator -d orgauth \
  -v tenant_id='T-新租户' -f /opt/orgauth/sql/ops/ensure-tenant-root.sql
# 输出末行 result 必须为 OK（该租户 root_units=1）
```

脚本只补 `unit_code=ROOT` 的根单元，不迁移存量节点归属、不写快照；节点归属仍只由触发器写入。
`V25` 已为存量租户回填 ROOT，本步骤只针对 V25 之后新增的租户。业务建子节点时，服务会在插入
`org_unit` 前用 `set_config('app.creating_parent_org_id', <父节点>, true)` 传入父节点，触发器按
“会话提示 → `org_hierarchy` 当前父 → 租户 ROOT”的优先级继承。

## 3. 配置矩阵（34 个 `ORGAUTH_*` + 8 个配套变量）
| 变量 | 默认值 | 生产建议 | 不设的后果 |
|:--|:--|:--|:--|
| `ORGAUTH_ADMIN_AUTH_MODE` | `dev` | `gateway`（有 IdP）/ `local`（无 IdP/air-gap） | 落到 dev：信任 `X-Tenant-Id/X-Actor-Id`，改 header 即可越权读写；prod profile 下直接拒绝启动 |
| `ORGAUTH_GATEWAY_SECRET` | 空 | `openssl rand -base64 32` | gateway 模式为空→启动闸门拒绝；弱密钥等于不做网关校验（闸门提示写的是 `ORGAUTH_ADMIN_GATEWAY_SECRET`，实际生效的是本名） |
| `ORGAUTH_ADMIN_TOKEN_SECRET` | 空 | `openssl rand -base64 48` | local 模式拒绝启动；密钥为空时任何人都能伪造管理员 Token |
| `ORGAUTH_ADMIN_TOKEN_TTL` | `1800` | `1800`–`28800` | 取默认；设 0/负数会回落 1800 |
| `ORGAUTH_LOCAL_ADMIN_USERNAME` | 空 | 仅 local 填 | local 登录 401「fallback 未配置」 |
| `ORGAUTH_LOCAL_ADMIN_PASSWORD` | 空 | 强口令 ≥12 位 | 同上 |
| `ORGAUTH_LOCAL_ADMIN_TENANT` | 空 | 库中真实 `tenant_id` | 同上；登录审计也写不进（tenant 为空直接跳过） |
| `ORGAUTH_LOCAL_ADMIN_PARTY` | 空 | 该租户真实 `party_id` | 同上；令牌主体与 `/check` 的 `subject.party_id` 不一致会 403 |
| `ORGAUTH_LOCAL_ADMIN_ROLE` | `platform_admin` | `platform_admin` / `tenant_admin` | 角色由令牌自报，填错会绕过管理端 RBAC |
| `ORGAUTH_ACT_AS_ENABLED` | `true` | 演示/排障按需；生产可设 `false` 关闭 | 关闭后前端不显示「切换查看身份」，后端完全忽略 `X-Act-As` |
| `ORGAUTH_ADMIN_AUTH_DEMO_LOGIN_ENABLED` | `false` | 仅公开体验站可设 `true` | 开启后登录页出现「一键登录（演示）」，直接以本地管理员身份登录；客户生产环境必须 false |

> 演示站的 AI 工具网关需要 `SPRING_PROFILES_ACTIVE="prod,demo"`：只有 `demo` profile 才注册演示处理器 `mail.send`
> （`DemoMailSendToolHandler`），否则 `/api/v1/ai/tools/mail.send/invoke` 返回 404 `TOOL_NOT_REGISTERED`；
> 客户生产环境不要加 `demo`（该处理器不发邮件，只回显参数）。
| `ORGAUTH_CHECK_REQUIRE_API_KEY` | `false` | `true` | prod 下拒绝启动；不设则任何人可调 `/check` 并写脏判定日志 |
| `ORGAUTH_CHECK_API_KEY` | 空 | `openssl rand -hex 24` | 上项为 true 时拒绝启动；为空再关开关＝外部调用无凭据 |
| `ORGAUTH_CHECK_API_KEY_NAME` | 空 | 调用方系统名（如 `NC`） | `authz_decision_log.client_id` 记 NULL，指标无法按调用方归因；禁止填 `SANDBOX` |
| `ORGAUTH_INTERNAL_TOKEN` | 空 | `openssl rand -base64 48`，三服务一致 | `/internal/**` 一律 401：org→assign 迁移、authz 快照回填全失败 |
| `ORGAUTH_ORG_PORT` | `18081` | 与网关代理一致 | 与前端/网关不一致→500；被占用则启动失败 |
| `ORGAUTH_ASSIGN_PORT` | `18083` | 同上 | 只改端口不改 base-url，org 会打到旧端口（表现为超时） |
| `ORGAUTH_AUTHZ_PORT` | `18084` | 同上 | `/check` 代理 502 |
| `ORGAUTH_FRONTEND_PORT` | `15173` | 仅构建/预览 | 生产用 Nginx 托管 dist 时无影响 |
| `ORGAUTH_ASSIGN_BASE_URL` | `http://127.0.0.1:18083` | 按实际地址，跨机用内网 IP | 分机部署时 org 调不到 assign，变更执行/人员迁移全失败 |
| `ORGAUTH_ORG_BASE_URL` | `http://127.0.0.1:18081` | 按实际地址 | authz 快照回填失败，权限体检缺数据（判定主链路不受影响） |
| `ORGAUTH_RATE_LIMIT_ENABLED` | `true` | `true` | 关闭后登录/check 无限流，可被暴力破解或刷爆判定日志 |
| `ORGAUTH_RATE_LIMIT_LOGIN_PER_MINUTE` | `10` | `5`–`10` | 取默认；过大削弱撞库防护 |
| `ORGAUTH_RATE_LIMIT_CHECK_PER_MINUTE` | `600000` | `≥ 峰值 QPS × 60 × 1.5`（默认已覆盖约 10,000 req/s） | 太小业务被 429（旧默认 120/min 已在生产集成首日实测触发）；太大失去保护（单机内存计数，多实例需网关限流） |
| `ORGAUTH_CHANGE_STALE_HOURS` | `24` | `24` | 卡住的变更单不标记 STALE，无人处理 |
| `ORGAUTH_CHANGE_LOG_RETENTION_DAYS` | `180` | 按合规要求 | 保留期与审计要求不符 |
| `ORGAUTH_AUTHZ_SNAPSHOT_CONSUMER` | `true` | `true` | 关闭后快照停止积累，权限体检与切读路径缺数据 |
| `ORGAUTH_AUTHZ_SNAPSHOT_BATCH` | `100` | `100`–`500` | 取默认；过大单次回填占满连接 |
| `ORGAUTH_FLYWAY_LOCATIONS` | `classpath:db/platform` | 保持默认 | 改了找不到 DDL；本包 `FLYWAY_ENABLED=false` 时该项无效 |
| `ORGAUTH_PLUGINS_DIR` | `./plugins`（按 **jar 所在目录**解析，不是启动目录） | `/opt/orgauth/plugins`（绝对路径） | 相对路径落到 `<jar目录>/plugins`；目录不存在时平台仍启动但打 WARN，插件不加载（ISV 插件静默失效） |
| `ORGAUTH_BRAND_DEMO_NOTICE` | 空（不显示提示） | **生产留空**；仅演示/试用环境填提示文案，如 `演示环境：数据每天 03:00 自动重置，请勿录入真实数据。`（随配置重启生效，见 `env.example` §12） | 留空即不显示（生产正确默认）。若启用了每天 03:00 的 `demo-reset` 却未设置，使用者不会被告知“数据会重置、勿录真实数据” |
| `ORGAUTH_HOME` | `/opt/orgauth` | `/opt/orgauth` | start.sh/smoke.sh 找不到 jar/日志/sql（不影响 Java 服务） |
| `ORGAUTH_SMOKE_TENANT` | `T-SYSTEM` | 客户真实租户 | 冒烟只证明引擎可用，不覆盖客户数据 |
| `ORGAUTH_SMOKE_PARTY` | `P-SMOKE` | 客户真实人员 | 空库下 `/check` 返回 1005 仍判通过 |
| `ORGAUTH_SMOKE_ORG_ID` | `ORG-SMOKE` | 客户真实组织 | 仅影响冒烟请求体 |
| `ORGAUTH_WEB_URL` | 空 | `http://<前端地址>` | 空则跳过前端检查，冒烟只覆盖后端 |

| 配套变量（非 `ORGAUTH_` 前缀） | 默认值 | 生产建议 | 不设的后果 |
|:--|:--|:--|:--|
| `DB_HOST` / `DB_PORT` / `DB_NAME` | `localhost` / `5432` / `orgauth` | 实际库地址 | 连错库或连不上，`/health` 返回 503 |
| `DB_USER` | `orgauth_core/org/assign/authz`（**不存在**） | `orgauth_app` | 角色不存在→启动即失败；用 `postgres` 会绕过 RLS，隔离形同虚设 |
| `DB_PASSWORD` | 空 | 应用口令 | 认证失败，服务起不来 |
| `ADMIN_DB_USER` / `ADMIN_DB_PASSWORD` | `orgauth_migrator` / 空（走 .pgpass） | 迁移口令 | `verify-linux.sh` 的台账/演示数据检查降级 WARN（V34 后 app 看不到台账，属设计） |
| `SERVER_ADDRESS` | `127.0.0.1`（`start.sh` 导出） | `127.0.0.1` | 不设时监听所有网卡，公网可直连 18081/18083/18084 |
| `FLYWAY_ENABLED` | `true` | `false` | psql 建库后为 true 会因「非空 schema 无 history 表」启动失败 |
| `SPRING_PROFILES_ACTIVE` | 空 | `prod` | 不设则不触发启动闸门，dev 认证模式可静默上线 |
| `JAVA_OPTS` | 空 | `-Xms512m -Xmx1024m -Dfile.encoding=UTF-8` | 堆过小易 OOM；缺 `file.encoding` 中文日志与数据可能乱码 |

## 4. 常见故障
1. **端口占用**：`sudo ss -ltnp | grep -E ':(18081|18083|18084)'`。停占用进程，或改 `ORGAUTH_*_PORT` **并同步** `ORGAUTH_ASSIGN_BASE_URL`；只改一个会让 org 打到旧 assign。
2. **BOM/CRLF 导致脚本崩**：报 `$'\357\273\277...': command not found` 或 `syntax error near unexpected token '$'\r''`。修：`sed -i '1s/^\xEF\xBB\xBF//' *.sh && dos2unix *.sh /etc/orgauth/orgauth.env`；校验 `head -c3 start.sh | xxd` 不应是 `efbbbf`。
3. **jar 被占用无法覆盖**：`cp: cannot create regular file ...: Text file busy`。先 `systemctl stop orgauth-org`（或 `kill $(cat /opt/orgauth/run/orgauth-org.pid)`）再覆盖；仍占用则 `rm -f` 后 cp（旧 inode 被运行进程持有）。禁止直接覆盖运行中的 jar。
4. **RLS 导致脚本查询为空**：psql 直连查业务表 0 行通常不是丢数据，而是没设租户上下文（fail-closed）。先 `SET app.current_tenant='T-SYSTEM';` 再查；`verify.sql` 已自带该 SET，不要删。
5. **启动被闸门拒绝**：日志出现「OrgAuth启动闸门：拒绝启动」，按提示补 gateway-secret / token-secret / check-api-key；`prod` + `mode=dev` 一定失败，这是设计行为，没有关闭开关。
6. **健康检查 503（db DOWN）**：用同一 `DB_USER` 手动 `psql` 试连；确认 `orgauth_app` 已 `LOGIN`、`pg_hba.conf` 允许该网段，且 `DB_NAME` 拼写正确（不是 `orgauth_restore_*` 演练库）。
7. **插件装了却不生效**：先搜日志 `插件目录解析为`，确认解析出的绝对路径；默认 `./plugins` 按 **jar 所在目录**解析而不是启动目录，从 `bin/` 启动时通常落不到 `/opt/orgauth/plugins`。出现 WARN `插件目录不存在或不是目录` 即配置问题：把 `ORGAUTH_PLUGINS_DIR` 改成绝对路径后重启。平台此时仍正常启动，只是 SPI 全部用内置默认实现。

## 5. CentOS 7 部署常见坑

CentOS 7 已于 2024-06 EOL，官方源与多数安全源陆续下线。以下 7 条来自 CentOS 7 + PG14 实机部署验证：

1. **官方源 EOL，`yum` 挂住不报错**
   现象：`yum install` 长时间停在 `Loading mirror speeds` 或最终超时，但不给出明确 404。
   处置：重写 `/etc/yum.repos.d/CentOS-Base.repo`，指向 `mirrors.aliyun.com/centos-vault/7.9.2009/`；**硬编码 `7.9.2009`，不要改全局 `$releasever`**（改了会连带搞坏 docker-ce 等第三方源）。
2. **EPEL / docker-ce 源失效导致 `yum makecache` 整体失败**
   现象：一个不可达 repo 让 `makecache` 返回非 0，后续 `yum` 全部不可用。
   处置：把失效 repo 文件移出 `/etc/yum.repos.d/`（`mv ... /tmp/`），`yum clean all` 后重试；不要保留 `enabled=1` 的死源。
3. **CentOS 7 没有 PG16 官方包，现场用 PG14**
   现象：`pgdg16` 源或阿里/腾讯/华为/中科大镜像均 404，找不到 `postgresql16-server`。
   处置：CentOS 7 已 EOL，**不要死磕 PG16**；用阿里云镜像装 **PG14**（`postgresql14-server` +
   `postgresql14-contrib`），已在真机完整验证。13 / 14 / 16 三者均为支持版本（已验 13、14、16）；
   13 已停维，仅兼容存量。迁移前先 `psql --version`，并确认 `ltree` 扩展可用。
4. **宿主机 5432 已被占用**
   现象：起容器/新实例时报端口冲突，或误连到旧实例。
   处置：容器映射到 **15432**，不动宿主机已有实例；应用连接串显式写 `:15432`，`DB_PORT` 同步修改。
5. **sshd 因反向 DNS 卡住（TCP 通但不回 banner）**
   现象：`ssh` 连上后长时间无响应，`ss -tn` 显示连接 ESTABLISHED 但无数据。
   处置：`/etc/ssh/sshd_config` 增加 `UseDNS no`，`systemctl restart sshd`；内网无 DNS 时也可把客户端 `GSSAPIAuthentication no`。
6. **SSH 后台进程占住通道导致连接挂起**
   现象：远程执行 `nohup java -jar ... &` 后 shell 不返回，或断开 SSH 服务被带走。
   处置：用 `setsid nohup <cmd> </dev/null >/path/app.log 2>&1 &` 完全脱离终端；脚本里不要依赖交互式 stdin，长任务统一写 pid/log 文件。
7. **SELinux 导致 nginx 502 且 error.log 无记录**
   现象：`getenforce` 为 `Enforcing` 时，nginx 反代后端一律 502，但 `/var/log/nginx/*.error.log` 没有 upstream 记录。
   处置：`getsebool httpd_can_network_connect` 若为 `off`，执行 `sudo setsebool -P httpd_can_network_connect 1` 后
   `systemctl reload nginx`。不要用 `setenforce 0` 关闭 SELinux。

升级/回滚与备份：见 `platform/ops/` 下的备份/恢复脚本；本包只负责首次安装。
