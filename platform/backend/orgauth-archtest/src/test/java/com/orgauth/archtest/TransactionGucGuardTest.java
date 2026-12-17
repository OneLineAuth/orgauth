package com.orgauth.archtest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 手动 new TransactionTemplate 会绕过 TenantRlsInterceptor；
 * 文件里必须显式 set_config('app.current_tenant', ...)。
 */
class TransactionGucGuardTest {

    private static final Pattern TX = Pattern.compile("new\\s+TransactionTemplate\\s*\\(");
    private static final Pattern GUC = Pattern.compile(
            "set_config\\(\\s*[\"']app\\.current_tenant[\"']|SET\\s+LOCAL\\s+app\\.current_tenant");

    @Test
    void manualTransactionTemplateMustSetTenantGuc() throws IOException {
        Path root = findBackendDir();
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("/test/"))
                    .filter(p -> !p.toString().contains("\\test\\"))
                    .filter(p -> !p.toString().contains("target"))
                    .toList()) {
                String src = Files.readString(file, StandardCharsets.UTF_8);
                if (TX.matcher(src).find() && !GUC.matcher(src).find()) {
                    violations.add(root.relativize(file).toString());
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "new TransactionTemplate 未显式设置 app.current_tenant：\n" + String.join("\n", violations));
    }

    private static Path findBackendDir() {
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
}
