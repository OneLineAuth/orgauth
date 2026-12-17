package com.orgauth.archtest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 只增表（V36 权限清单）禁止 mapper 使用 ON CONFLICT ... DO UPDATE。
 * 只增清单从 V36 解析，不手抄第二份。
 */
class AppendOnlyUpsertGuardTest {

    private static final Pattern APPEND_BLOCK = Pattern.compile(
            "v_append_only\\s*:=\\s*v_key\\s+IN\\s*\\((.*?)\\);", Pattern.DOTALL);
    private static final Pattern TABLE_LITERAL = Pattern.compile("'([a-z_]+\\.[a-z_]+)'");
    private static final Pattern INSERT = Pattern.compile(
            "INSERT\\s+INTO\\s+([a-z_]+\\.[a-z_]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DO_UPDATE = Pattern.compile(
            "ON\\s+CONFLICT[\\s\\S]{0,1500}?DO\\s+UPDATE", Pattern.CASE_INSENSITIVE);

    @Test
    void appendOnlyTablesMustNotUseDoUpdate() throws IOException {
        Set<String> appendOnly = parseAppendOnly();
        assertTrue(appendOnly.size() >= 7, "V36 只增清单解析过少：" + appendOnly);
        Path backend = findBackend();
        List<String> violations = new java.util.ArrayList<>();
        try (Stream<Path> files = Files.walk(backend)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("target"))
                    .filter(p -> !p.toString().contains("/test/"))
                    .filter(p -> !p.toString().contains("\\test\\"))
                    .toList()) {
                String src = Files.readString(file, StandardCharsets.UTF_8);
                Matcher conflict = DO_UPDATE.matcher(src);
                while (conflict.find()) {
                    String before = src.substring(0, conflict.start());
                    Matcher insert = INSERT.matcher(before);
                    String table = null;
                    while (insert.find()) {
                        table = insert.group(1).toLowerCase();
                    }
                    if (table != null && appendOnly.contains(table)) {
                        int line = src.substring(0, conflict.start()).split("\n", -1).length;
                        violations.add(backend.relativize(file) + ":" + line + " -> " + table);
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "只增表出现 DO UPDATE：\n" + String.join("\n", violations));
    }

    private static Set<String> parseAppendOnly() throws IOException {
        Path v36 = findSqlDir().resolve("V36__app_privileges.sql");
        String sql = Files.readString(v36, StandardCharsets.UTF_8);
        Matcher block = APPEND_BLOCK.matcher(sql);
        if (!block.find()) {
            throw new IllegalStateException("V36 未找到 v_append_only 清单");
        }
        Set<String> out = new LinkedHashSet<>();
        Matcher table = TABLE_LITERAL.matcher(block.group(1));
        while (table.find()) {
            out.add(table.group(1));
        }
        return out;
    }

    private static Path findBackend() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (p != null) {
            Path candidate = p.resolve("platform").resolve("backend");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到 platform/backend");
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
