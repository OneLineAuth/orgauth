package com.orgauth.archtest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 种子脚本的租户上下文护栏（状态机）。
 *
 * <p>背景（rc2 现场重装暴露）：{@code platform/sql/demo/demo-seed.sql} 在文件中段
 * {@code RESET app.current_tenant} 之后继续 INSERT 到 FORCE RLS 表，报
 * {@code 42501 new row violates row-level security policy for table "role"}，
 * psql 退出码 3。主体数据已提交，但按"退出码非 0 即停"会被判整步失败。</p>
 *
 * <p>规则：逐行扫描，维护"租户上下文是否开启"。遇到 RESET 后若还有 orgauth_* 的 DML、
 * 且中间没有新的 SET，即判失败。文件末尾再补一个 RESET <b>不能</b>掩盖中间的空窗——
 * 这一点是上一版护栏写错的地方（用"最后一个 RESET 之后"判断会被 EOF RESET 骗过）。</p>
 */
class SeedTenantContextGuardTest {

    private static final Pattern SET = Pattern.compile(
            "(?im)^\\s*SET\\s+app\\.current_tenant\\s*=");
    private static final Pattern RESET = Pattern.compile(
            "(?im)^\\s*RESET\\s+app\\.current_tenant\\s*;");
    private static final Pattern DML = Pattern.compile(
            "(?im)^\\s*(INSERT\\s+INTO|UPDATE|DELETE\\s+FROM)\\s+orgauth_");

    /** 从 user.dir 往上找含 platform/sql 的目录，避免依赖测试运行目录层级。 */
    private static Path findRepoRoot() {
        Path p = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (p != null) {
            if (Files.isDirectory(p.resolve("platform").resolve("sql"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到仓库根（含 platform/sql）：" + System.getProperty("user.dir"));
    }

    @Test
    void seedScriptsMustNotWriteWhileTenantContextIsReset() throws IOException {
        Path root = findRepoRoot();
        List<String> offenders = new ArrayList<>();
        List<String> missing = new ArrayList<>();

        for (String rel : new String[]{
                "platform/sql/demo/demo-seed.sql",
                "platform/sql/init-demo.sql",
                "platform/sql/demo/demo-fix-admin.sql",
                "platform/sql/demo/demo-fix-perms.sql",
                "platform/sql/demo/scenario-scopes.sql"}) {
            Path p = root.resolve(rel);
            if (!Files.exists(p)) {
                missing.add(rel);
                continue;
            }
            String[] lines = new String(Files.readAllBytes(p), StandardCharsets.UTF_8).split("\n", -1);
            boolean seenControl = false;
            boolean contextOn = false;
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (SET.matcher(line).find()) {
                    seenControl = true;
                    contextOn = true;
                } else if (RESET.matcher(line).find()) {
                    seenControl = true;
                    contextOn = false;
                } else if (DML.matcher(line).find() && seenControl && !contextOn) {
                    offenders.add(rel + ":" + (i + 1) + " -> " + line.trim());
                }
            }
        }

        assertTrue(missing.isEmpty(), "护栏要检查的种子脚本不存在（路径写错会让护栏空转）：" + missing);
        assertTrue(offenders.isEmpty(),
                "RESET app.current_tenant 之后仍有 orgauth_ DML（FORCE RLS 会 42501）：" + offenders);
    }
}