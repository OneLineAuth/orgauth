package com.orgauth.authz.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v1.3 S3 反向断言：<b>内核代码与迁移里不得出现任何具体字段名</b>。
 *
 * <p>"薪酬/身份证/报价"这类字段属于客户语义，只能存在于数据行、文档与测试 fixture。
 * 一旦写进 main 代码或迁移，内核就开始内置某家客户的字段口径——这正是
 * 「禁止内置任何字段名」要拦住的事。评审很难逐行发现，所以做成构建失败。</p>
 *
 * <p><b>扫描范围</b>：{@code platform/backend/**}{@code /src/main/java}、
 * {@code platform/sdk-java/src/main/java}、{@code platform/sql/V*.sql}。
 * 不扫 src/test：测试 fixture 需要这些词来证明规则可以被检出（否则断言空转）。</p>
 *
 * <p><b>与 ci.ps1 的关系</b>：这里做模块内快速失败；CI 的禁词扫描是同一规则的第二道闸，
 * 覆盖非 Maven 直接运行与跨模块新增目录。两处都改才算门禁真的生效。</p>
 */
class FieldAccessNoBusinessFieldNamesTest {

    /** 客户字段名禁词。只允许出现在文档、测试 fixture、以及本测试源码里。 */
    private static final List<String> FORBIDDEN_FIELD_TERMS = List.of(
            "salary", "id_card", "身份证号", "薪酬");

    @Test
    @DisplayName("S3 反向：authz/sdk 主代码与 V*.sql 中无具体字段名")
    void mainCodeAndMigrationsContainNoBusinessFieldNames() throws IOException {
        Path platform = platformRoot();
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> backendModules = Files.list(platform.resolve("backend"))) {
            for (Path module : backendModules.filter(Files::isDirectory).toList()) {
                Path mainJava = module.resolve("src/main/java");
                if (Files.isDirectory(mainJava)) {
                    collect(mainJava, ".java", sources);
                }
            }
        }
        Path sdkMain = platform.resolve("sdk-java/src/main/java");
        if (Files.isDirectory(sdkMain)) {
            collect(sdkMain, ".java", sources);
        }
        Path sql = platform.resolve("sql");
        if (Files.isDirectory(sql)) {
            try (Stream<Path> files = Files.list(sql)) {
                sources.addAll(files.filter(Files::isRegularFile)
                        // 只从 V33（S3 起点）起扫：V1/V2 是存量 schema，含历史敏感列定义，
                        // 不属于本机制的改动面；新迁移不得再写具体字段名。
                        .filter(path -> migrationVersion(path.getFileName().toString()) >= 33)
                        .toList());
            }
        }

        assertTrue(sources.size() >= 30,
                "扫描集过小（" + sources.size() + " 个文件），路径解析可能错了，断言会空转");

        List<String> hits = new ArrayList<>();
        for (Path file : sources) {
            String text = Files.readString(file, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            for (String term : FORBIDDEN_FIELD_TERMS) {
                if (text.contains(term.toLowerCase(Locale.ROOT))) {
                    hits.add(platform.relativize(file) + " → " + term);
                }
            }
        }
        assertTrue(hits.isEmpty(),
                "内核不得内置任何具体字段名（字段规则属于客户语义，应只存数据行）：\n"
                        + String.join("\n", hits));
    }

    @Test
    @DisplayName("S3 反向自检：禁词匹配器必须真的能命中（避免规则空转）")
    void matcherIsNotVacuous() {
        String sample = "private String " + "salary" + ";";
        assertTrue(containsForbiddenTerm(sample));
        assertFalse(containsForbiddenTerm("private String fieldPattern;"));
    }

    private static boolean containsForbiddenTerm(String text) {
        String lowered = text.toLowerCase(Locale.ROOT);
        for (String term : FORBIDDEN_FIELD_TERMS) {
            if (lowered.contains(term.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 解析 {@code V<number>__*.sql} 的版本号；不是迁移文件返回 -1。 */
    private static int migrationVersion(String fileName) {
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("^V(\\d+)__.*\\.sql$").matcher(fileName);
        if (!matcher.matches()) {
            return -1;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void collect(Path root, String suffix, List<Path> out) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            out.addAll(files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(suffix))
                    .toList());
        }
    }

    /**
     * 模块根优先取 surefire 的 {@code basedir}（构建目录可能被重定向，不能用 class 输出路径反推）；
     * 再向上两级得到 platform：{@code platform/backend/orgauth-authz → backend → platform}。
     */
    private static Path platformRoot() {
        Path candidate = Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
                .toAbsolutePath().normalize();
        for (int depth = 0; depth < 4 && candidate != null; depth++) {
            if (Files.isDirectory(candidate.resolve("backend"))
                    && Files.isDirectory(candidate.resolve("sql"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new AssertionError("找不到 platform 根目录（basedir="
                + System.getProperty("basedir") + ", user.dir=" + System.getProperty("user.dir") + "）");
    }
}
