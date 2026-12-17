package com.orgauth.test.constraint;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 一个 JVM 共用一个真实 PostgreSQL 容器（Testcontainers）。
 *
 * <p><b>DDL 唯一来源 = {@code platform/sql/}（V1→V26），本模块不携带任何建表语句。</b>
 * 夹具自带"迷你 DDL"必然与生产分叉：三个月后生产加了约束、夹具没跟上，测试永远是绿的、
 * 缺陷全在生产。与"模块不得自带 Flyway 迁移"是同一个原则。</p>
 *
 * <p>加载顺序（与 Flyway / run-all.ps1 一致）：</p>
 * <pre>
 * V1__bootstrap   扩展 + 5 个 schema
 * V2__core        tenant / legal_entity / party / ...
 * V3__org         org_view_definition / org_unit / org_hierarchy / org_change_event / ...
 * V4__assign      assignment / org_membership / reporting_relationship
 * V5__authz       resource_type / permission / role / scope_policy / role_assignment / ...
 * V6__integration
 * V7__rls         4 个角色 + 授权 + 28 张表 RLS
 * V8__seed        默认视图 / 系统资源与权限 / 示例角色
 * V9..V26         与 run-all.ps1 清单一致（V25 隔离单元、V26 父继承提示）
 * 50_testdata.sql 测试数据（无 DDL）
 * 90_guards.sql   G-1 触发器（仅 -Dorgauth.db.guards=true，作为 V9 的前置验证）
 * </pre>
 *
 * <p><b>连接身份</b>：V7 的 {@code orgauth_app} 是 NOLOGIN 角色（口令由环境注入），
 * 测试不单独登录，而是以容器超级用户连接后 {@code SET ROLE orgauth_app}——
 * 权限与 RLS 仍按该角色判定，与生产连接同构。</p>
 */
final class PgFixture {

    private static final Logger log = LoggerFactory.getLogger(PgFixture.class);

    static final String SUPER_USER = "orgauth_super";
    static final String SUPER_PASSWORD = "orgauth_super_pwd";
    static final String APP_ROLE = "orgauth_app";

    // -------------------------------------------------------------------------
    // 外部库模式（2026-11-05 新增）
    //
    // 没有 Docker 的环境（如本地开发机、受限 CI）跑不了 Testcontainers。
    // 指定 -Dorgauth.it.url 后，夹具不再启动容器、不再执行 V1-V8 迁移，
    // 直接连接一个「已经由 run-all.ps1 / build-db.ps1 建好」的库。
    //
    // 连接身份建议用 postgres 超级用户：
    //   · 造数据需要绕过 RLS（超级用户本身 BYPASSRLS）；
    //   · 应用身份用例仍通过 SET ROLE orgauth_app 切换，权限与 RLS 照常生效
    //     （SET ROLE 到非超级用户后，会话即失去超级用户权限）。
    //
    // 与容器模式的差异（必须在报告里写明，不要当成等价）：
    //   · 不验证「从零建库」这条路径（那条由 verify.sql 覆盖）；
    //   · 数据库版本以实际环境为准（本地是 PG 13，容器模式固定 PG 14）；
    //   · 测试数据会留在库里，不自动清理（用例用独立 tenant，互不干扰）。
    // -------------------------------------------------------------------------
    private static final String EXTERNAL_URL = System.getProperty("orgauth.it.url", "").trim();
    private static final String EXTERNAL_USER = System.getProperty("orgauth.it.user", "postgres");
    private static final String EXTERNAL_PASSWORD = System.getProperty("orgauth.it.password", "");


    /** 生产脚本，顺序敏感，禁止调整。 */
    private static final String[] MIGRATIONS = {
            "V1__bootstrap.sql",
            "V2__core.sql",
            "V3__org.sql",
            "V4__assign.sql",
            "V5__authz.sql",
            "V6__integration.sql",
            "V7__rls.sql",
            "V8__seed.sql",
            // V9：G-1 虚拟域隔离触发器 + 组织编码登记表（UAT-2 与 U01 的数据库落点）
            "V9__guards.sql",
            // V10-V26：与 run-all.ps1 清单保持一致，否则容器模式会缺表/缺触发器（假绿）。
            "V10__change_materialized.sql",
            "V11__change_no.sql",
            "V12__change_materializing_lease.sql",
            "V13__assignment_migration_mark.sql",
            "V14__change_execution_log.sql",
            "V15__authz_snapshot.sql",
            "V16__authz_org_view_snapshot.sql",
            "V17__import_batch.sql",
            "V18__identity_link.sql",
            "V19__import_batch_types.sql",
            "V20__resource_ownership.sql",
            "V21__explicit_deny.sql",
            "V22__decision_log_caller.sql",
            "V23__scope_dimension.sql",
            "V24__assignment_snapshot_legal_entity.sql",
            "V25__isolation_unit.sql",
            "V26__org_isolation_parent_hint.sql"
    };

    /** PG 14 是交付包第七部分要求的最低版本；镜像固定，避免"今天绿明天红"。 */
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:14.10"))
            .withDatabaseName("orgauth")
            .withUsername(SUPER_USER)
            .withPassword(SUPER_PASSWORD)
            // 时区锁 UTC：N18 的风险就是会话时区不同导致部分索引谓词不命中
            .withCommand("postgres", "-c", "timezone=UTC", "-c", "fsync=off", "-c", "full_page_writes=off")
            // 关闭容器复用：复用旧容器会让"表已存在 → 新约束不再补建"，正是我们要防的假绿
            .withReuse(false);

    private static boolean initialized;

    private PgFixture() {
    }

    static synchronized void ensureStarted() {
        if (initialized) {
            return;
        }
        if (externalMode()) {
            verifyExternalDatabase();
            initialized = true;
            return;
        }
        POSTGRES.start();
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), SUPER_USER, SUPER_PASSWORD)) {
            configure(connection);

            Path sqlDir = sqlDir();
            for (String script : MIGRATIONS) {
                Path file = sqlDir.resolve(script);
                if (!Files.isRegularFile(file)) {
                    throw new IllegalStateException("缺少生产脚本: " + file);
                }
                execute(connection, Files.readString(file, StandardCharsets.UTF_8), file.toString());
                log.info("已执行 {}", script);
            }

            execute(connection, read("db/50_testdata.sql"), "db/50_testdata.sql");
            log.info("已执行 50_testdata.sql（仅测试数据，无 DDL）");

            if (guardsEnabled()) {
                execute(connection, read("db/90_guards.sql"), "db/90_guards.sql");
                log.info("已装载 90_guards.sql：G-1（UAT-2 虚拟域隔离）走数据库触发器验证");
            } else {
                log.info("未装载 90_guards.sql（-Dorgauth.db.guards=false）：UAT-2 相关测试将跳过；"
                        + "V9__guards.sql 落地后应改为默认装载");
            }
            initialized = true;
        } catch (SQLException | IOException e) {
            POSTGRES.stop();
            throw new IllegalStateException("OrgAuth约束测试库初始化失败", e);
        }
    }

    static boolean guardsEnabled() {
        return Boolean.getBoolean("orgauth.db.guards");
    }

    /** 超级用户（BYPASSRLS）：用于造数据与跨租户前置准备。 */
    static Connection connectSuper() throws SQLException {
        ensureStarted();
        return configuredConnection();
    }

    /** 应用身份：SET ROLE orgauth_app，受 FORCE RLS 与表权限约束。 */
    static Connection connectApp() throws SQLException {
        ensureStarted();
        return connectionWithRole(APP_ROLE);
    }

    static String jdbcUrl() {
        ensureStarted();
        return externalMode() ? EXTERNAL_URL : POSTGRES.getJdbcUrl();
    }

    /** 是否使用外部库（不启容器）。由 -Dorgauth.it.url 决定。 */
    static boolean externalMode() {
        return !EXTERNAL_URL.isEmpty();
    }

    /**
     * 外部库的可用性校验：连不上、或没建表，都直接失败并给出可执行的提示，
     * 而不是让 10 个用例各自报一个看不懂的 SQLException。
     */
    private static void verifyExternalDatabase() {
        try (Connection connection = openExternalConnection()) {
            configure(connection);
            try (Statement statement = connection.createStatement();
                 ResultSet resultSet = statement.executeQuery(
                         "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                                 + "WHERE n.nspname = 'orgauth_core' AND c.relname = 'tenant'")) {
                if (!resultSet.next() || resultSet.getInt(1) == 0) {
                    throw new IllegalStateException(
                            "外部库尚未建表。请先执行 platform/sql/build-db.ps1 或 run-all.ps1。url=" + EXTERNAL_URL);
                }
            }
            log.info("外部库模式：{}（跳过容器与 V1-V8 迁移，数据库版本以实际环境为准）", EXTERNAL_URL);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "外部库连接失败：" + EXTERNAL_URL + " / user=" + EXTERNAL_USER
                            + "（检查 -Dorgauth.it.url/-Dorgauth.it.user/-Dorgauth.it.password）", e);
        }
    }

    private static Connection openExternalConnection() throws SQLException {
        return DriverManager.getConnection(EXTERNAL_URL, EXTERNAL_USER, EXTERNAL_PASSWORD);
    }

    private static Connection configuredConnection() throws SQLException {
        Connection connection = externalMode()
                ? openExternalConnection()
                : DriverManager.getConnection(POSTGRES.getJdbcUrl(), SUPER_USER, SUPER_PASSWORD);
        configure(connection);
        return connection;
    }

    private static Connection connectionWithRole(String role) throws SQLException {
        Connection connection = configuredConnection();
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET ROLE " + role);
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    private static void configure(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO orgauth_core, orgauth_org, orgauth_assign, "
                    + "orgauth_authz, orgauth_int, public");
            statement.execute("SET TIME ZONE 'UTC'");
        }
    }

    /** 定位 {@code platform/sql}：优先 -Dorgauth.sql.dir，否则从工作目录向上找。 */
    static Path sqlDir() {
        String configured = System.getProperty("orgauth.sql.dir");
        if (configured != null && !configured.isBlank()) {
            Path dir = Paths.get(configured).toAbsolutePath();
            if (Files.isRegularFile(dir.resolve("V1__bootstrap.sql"))) {
                return dir;
            }
            throw new IllegalStateException("-Dorgauth.sql.dir 下找不到 V1__bootstrap.sql: " + dir);
        }
        Path candidate = Paths.get("").toAbsolutePath();
        for (int depth = 0; depth < 6 && candidate != null; depth++) {
            Path direct = candidate.resolve("sql");
            if (Files.isRegularFile(direct.resolve("V1__bootstrap.sql"))) {
                return direct;
            }
            Path nested = candidate.resolve("platform").resolve("sql");
            if (Files.isRegularFile(nested.resolve("V1__bootstrap.sql"))) {
                return nested;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("找不到 platform/sql（可用 -Dorgauth.sql.dir 指定）；"
                + "注意：测试夹具不允许自带 DDL");
    }

    private static void execute(Connection connection, String script, String source) throws SQLException {
        for (String sql : SqlScript.split(script)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            } catch (SQLException e) {
                throw new SQLException("脚本 " + source + " 执行失败: " + e.getMessage()
                        + " | SQL=" + sql, e.getSQLState(), e);
            }
        }
    }

    private static String read(String resource) {
        try (InputStream input = PgFixture.class.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("classpath 上找不到 " + resource);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + resource + " 失败", e);
        }
    }

    /**
     * 极简 SQL 切分器：识别 {@code --} 行注释、单引号字符串、{@code $$...$$} / {@code $do$...$do$}
     * 美元引用块，只在顶层分号处切。
     */
    static final class SqlScript {

        private SqlScript() {
        }

        static List<String> split(String script) {
            List<String> statements = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            String dollarTag = null;
            int i = 0;
            int length = script.length();

            while (i < length) {
                char ch = script.charAt(i);

                if (dollarTag != null) {
                    if (script.startsWith(dollarTag, i)) {
                        current.append(dollarTag);
                        i += dollarTag.length();
                        dollarTag = null;
                    } else {
                        current.append(ch);
                        i++;
                    }
                    continue;
                }

                if (ch == '\'') {
                    current.append(ch);
                    int j = i + 1;
                    while (j < length) {
                        char inner = script.charAt(j);
                        current.append(inner);
                        if (inner == '\'') {
                            if (j + 1 < length && script.charAt(j + 1) == '\'') {
                                current.append('\'');
                                j += 2;
                                continue;
                            }
                            j++;
                            break;
                        }
                        j++;
                    }
                    i = j;
                    continue;
                }

                if (ch == '-' && i + 1 < length && script.charAt(i + 1) == '-') {
                    int newline = script.indexOf('\n', i);
                    i = newline < 0 ? length : newline;
                    continue;
                }

                if (ch == '$') {
                    int k = i + 1;
                    while (k < length && (Character.isLetterOrDigit(script.charAt(k)) || script.charAt(k) == '_')) {
                        k++;
                    }
                    if (k < length && script.charAt(k) == '$') {
                        dollarTag = script.substring(i, k + 1);
                        current.append(dollarTag);
                        i = k + 1;
                        continue;
                    }
                }

                if (ch == ';') {
                    String statement = current.toString().trim();
                    if (!statement.isEmpty()) {
                        statements.add(statement);
                    }
                    current.setLength(0);
                    i++;
                    continue;
                }

                current.append(ch);
                i++;
            }

            String trailing = current.toString().trim();
            if (!trailing.isEmpty()) {
                statements.add(trailing);
            }
            return statements;
        }
    }
}
