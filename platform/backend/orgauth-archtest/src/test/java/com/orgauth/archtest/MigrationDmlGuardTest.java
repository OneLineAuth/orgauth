package com.orgauth.archtest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 迁移里的数据 DML 必须声明租户可见性：
 * 要么带 app.current_tenant，要么显式 SET ROLE orgauth_sys。
 *
 * <p>FORCE RLS 下，migrator 对业务表的 DML 会静默命中 0 行；V11 就是这样漏掉回填的。
 */
class MigrationDmlGuardTest {

    private static final Pattern DML = Pattern.compile(
            "(?im)^\\s*(UPDATE|DELETE\\s+FROM|INSERT\\s+INTO)\\s+orgauth_");
    private static final Pattern TENANT = Pattern.compile("app\\.current_tenant");
    private static final Pattern SYS_ROLE = Pattern.compile(
            "(?im)^\\s*SET\\s+(LOCAL\\s+)?ROLE\\s+orgauth_sys\\s*;");

    /** 全局配置表（无 RLS），其 DML 不需要租户上下文。 */
    private static final Set<String> GLOBAL_ONLY = Set.of("V41__approval_callback.sql");

    @Test
    void everyMigrationDmlDeclaresVisibility() throws IOException {
        Path sqlDir = findSqlDir();
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.list(sqlDir)) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("V\\d+__.*\\.sql")).toList()) {
                String name = file.getFileName().toString();
                if (GLOBAL_ONLY.contains(name)) {
                    continue;
                }
                String sql = Files.readString(file, StandardCharsets.UTF_8);
                Matcher m = DML.matcher(sql);
                if (m.find() && !TENANT.matcher(sql).find() && !SYS_ROLE.matcher(sql).find()) {
                    int line = sql.substring(0, m.start()).split("\n", -1).length;
                    violations.add(name + ":" + line + " -> " + m.group().trim());
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "迁移 DML 缺少 app.current_tenant 或 SET ROLE orgauth_sys：\n"
                        + String.join("\n", violations));
    }

    private static Path findSqlDir() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (p != null) {
            Path candidate = p.resolve("platform").resolve("sql");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到 platform/sql");
    }
}
