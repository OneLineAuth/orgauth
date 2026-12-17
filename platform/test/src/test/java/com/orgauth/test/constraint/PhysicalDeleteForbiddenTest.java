package com.orgauth.test.constraint;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证规则：<b>物理删除拦截 / 删除即闭合</b>（UAT-4 / 架构文档 §9.2 第 4 条 / 包边界规范 G6）。
 *
 * <p>三段式验证：</p>
 * <ol>
 *   <li><b>静态扫描</b>：主代码（{@code src/main} 下 .java/.xml/.sql）不得出现 {@code DELETE FROM} /
 *       {@code deleteById(} / {@code truncate table} / {@code .remove(}（分区维护脚本除外）。</li>
 *   <li><b>权限闸</b>：应用角色不得拥有时态表的 DELETE 权限 —— <b>当前平台 DDL 未落地，见下</b>。</li>
 *   <li><b>语义闸</b>："删除"必须是 {@code UPDATE valid_to}，行数不变、历史仍可追溯。</li>
 * </ol>
 *
 * <p><b>已发现的生产 DDL 缺口（D9）</b>：V7__rls.sql 给 {@code orgauth_app} 授予了
 * 业务表的 {@code SELECT, INSERT, UPDATE, DELETE}，只对 {@code audit_log} 与决策日志回收了 DELETE/UPDATE。
 * 因此"应用角色 DELETE → 42501"这条断言在当前 DDL 下<b>不成立</b>，测试标记 {@code @Disabled}
 * 而不是放宽成"允许删除"——放宽就等于把 UAT-4 的数据库级防线删掉了。</p>
 */
class PhysicalDeleteForbiddenTest extends AbstractConstraintTest {

    private static final List<Pattern> FORBIDDEN = List.of(
            Pattern.compile("delete\\s+from"),
            Pattern.compile("deletebyid\\s*\\("),
            Pattern.compile("truncate\\s+table"),
            Pattern.compile("\\.remove\\s*\\(")
    );

    @Test
    @DisplayName("UAT-4a（静态扫描）：主代码不得出现物理 DELETE 语句/方法名")
    void mainSourcesMustNotContainPhysicalDelete() throws IOException {
        Path root = repoRoot();
        List<Path> sources = mainSources(root);
        Assumptions.assumeFalse(sources.isEmpty(),
                "主代码目录 src/main 尚未落地（Phase 1 未开工），静态扫描无对象——本条不是通过，是未执行");

        List<String> violations = new ArrayList<>();
        for (Path file : sources) {
            String content = Files.readString(file, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            for (Pattern pattern : FORBIDDEN) {
                Matcher matcher = pattern.matcher(content);
                while (matcher.find()) {
                    violations.add(root.relativize(file) + " → " + matcher.group());
                }
            }
        }

        assertThat(violations)
                .as("UAT-4：任何组织删除都必须落成 UPDATE valid_to（G6 门禁），出现物理删除即失败")
                .isEmpty();
    }

    @Test
    @DisplayName("UAT-4b（权限闸）：应用角色执行 DELETE → 42501 insufficient_privilege")
    void applicationRoleCannotPhysicallyDelete() throws Exception {
        try (Connection superConnection = newSuperConnection()) {
            String tenant = seedTenant(superConnection);
            String orgUnitId = "OU-" + uid();
            seedOrgUnit(superConnection, tenant, orgUnitId, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity");
        }

        try (Connection appConnection = newAppConnection()) {
            assertThat(booleanValue(appConnection,
                    "SELECT has_table_privilege(current_user, 'orgauth_org.org_unit', 'DELETE')"))
                    .as("应用角色不应拥有 org_unit 的 DELETE 权限")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("UAT-4c（语义闸）：删除即闭合——UPDATE valid_to 后行数不变、闭开区间立刻生效")
    void deleteMustBeImplementedAsClosingTheTemporalRange() throws Exception {
        try (Connection connection = newSuperConnection()) {
            String tenant = seedTenant(connection);
            String orgUnitId = "OU-" + uid();

            seedOrgUnit(connection, tenant, orgUnitId, "EMPLOYMENT", null,
                    ts("2024-01-01T00:00:00Z"), "infinity");

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_unit
                     WHERE org_unit_id = ? AND valid_from <= ? AND valid_to > ?
                    """, orgUnitId, ts("2024-06-01T00:00:00Z"), ts("2024-06-01T00:00:00Z")))
                    .as("失效前必须能查到")
                    .isEqualTo(1L);

            // "删除"的唯一正确实现：闭合 valid_to（业务上是撤销日）
            int updated = update(connection, """
                    UPDATE orgauth_org.org_unit SET valid_to = CAST(? AS timestamptz),
                                                   record_status = 'SUPERSEDED'
                     WHERE org_unit_id = ? AND transaction_to = 'infinity'::timestamptz
                    """, ts("2024-07-01T00:00:00Z"), orgUnitId);
            assertThat(updated).isEqualTo(1);

            assertThat(count(connection, "SELECT count(*) FROM orgauth_org.org_unit WHERE org_unit_id = ?",
                    orgUnitId))
                    .as("物理行数不得减少——否则历史审计断裂")
                    .isEqualTo(1L);

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_unit
                     WHERE org_unit_id = ? AND valid_from <= ? AND valid_to > ?
                    """, orgUnitId, ts("2024-07-01T00:00:00Z"), ts("2024-07-01T00:00:00Z")))
                    .as("闭开区间：valid_to 当日即失效，as_of 恰好等于 valid_to 时不得命中（UAT-3）")
                    .isZero();

            assertThat(count(connection, """
                    SELECT count(*) FROM orgauth_org.org_unit
                     WHERE org_unit_id = ? AND valid_from <= ? AND valid_to > ?
                    """, orgUnitId, ts("2024-06-30T23:59:59Z"), ts("2024-06-30T23:59:59Z")))
                    .as("失效前一秒仍可追溯")
                    .isEqualTo(1L);
        }
    }

    private Path repoRoot() {
        Path candidate = Paths.get("").toAbsolutePath();
        for (int depth = 0; depth < 6 && candidate != null; depth++) {
            if (Files.isDirectory(candidate.resolve("platform")) || Files.isDirectory(candidate.resolve("sql"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        return Paths.get("").toAbsolutePath();
    }

    private List<Path> mainSources(Path root) throws IOException {
        List<Path> sources = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return sources;
        }
        try (Stream<Path> stream = Files.walk(root, 8)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> path.toString().replace('\\', '/').contains("src/main/"))
                    .filter(path -> {
                        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                        return name.endsWith(".java") || name.endsWith(".xml") || name.endsWith(".sql");
                    })
                    .filter(path -> !path.toString().replace('\\', '/').contains("partition"))
                    .forEach(sources::add);
        }
        return sources;
    }
}
