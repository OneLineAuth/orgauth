package com.orgauth.archtest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ActAsService 的公开入口若直接调用 mapper，必须标 @Transactional。
 * 自调用会绕过 Spring 代理 → TenantRlsInterceptor 不执行 → FORCE RLS 下静默 0 行。
 */
class ActAsTransactionalGuardTest {

    private static final Pattern METHOD = Pattern.compile(
            "(?m)^\\s*public\\s+[\\w<>,.?\\s]+\\s+(\\w+)\\s*\\(");

    @Test
    void publicMapperMethodsMustBeTransactional() throws IOException {
        Path file = findActAsService();
        String src = Files.readString(file, StandardCharsets.UTF_8);
        String[] lines = src.split("\\R", -1);
        List<String> violations = new ArrayList<>();

        Matcher m = METHOD.matcher(src);
        while (m.find()) {
            String name = m.group(1);
            if ("ActAsService".equals(name)) {
                continue;
            }
            int bodyStart = src.indexOf('{', m.end());
            if (bodyStart < 0) {
                continue;
            }
            int depth = 0;
            int bodyEnd = -1;
            for (int i = bodyStart; i < src.length(); i++) {
                char c = src.charAt(i);
                if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) { bodyEnd = i; break; }
                }
            }
            if (bodyEnd < 0) {
                continue;
            }
            String body = src.substring(bodyStart, bodyEnd + 1);
            if (!body.contains("mapper.")) {
                continue;
            }
            int lineNo = src.substring(0, m.start()).split("\\R", -1).length;
            boolean annotated = false;
            for (int i = Math.max(0, lineNo - 8); i < lineNo - 1; i++) {
                if (lines[i].contains("@Transactional")) {
                    annotated = true;
                    break;
                }
            }
            if (!annotated) {
                violations.add(name + " (line " + lineNo + ")");
            }
        }
        assertTrue(violations.isEmpty(),
                "ActAsService 的公开方法直接调用 mapper 但未标 @Transactional："
                        + String.join(", ", violations)
                        + "（自调用绕过代理 → RLS 静默 0 行）");
    }

    private static Path findActAsService() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (p != null) {
            Path candidate = p.resolve("platform/backend/orgauth-authz/src/main/java/com/orgauth/authz/app/ActAsService.java");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到 ActAsService.java");
    }
}
