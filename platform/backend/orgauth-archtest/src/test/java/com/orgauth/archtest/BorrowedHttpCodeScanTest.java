package com.orgauth.archtest;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 禁止把 HTTP 状态码借来当业务码：{@code "TS-<域>-<3位状态码>"}。
 *
 * <p>白名单按**文件路径**登记，不按行号：行号会因任意注释移动而失配。
 * 白名单文件必须自证旧码已 {@code @Deprecated(forRemoval = true)}，且最多 1 处；
 * 否则说明旧码还在被正常使用，或同一文件在积累技术债。</p>
 */
class BorrowedHttpCodeScanTest {

    private static final Pattern BORROWED =
            Pattern.compile("\"TS-[A-Z]+-(400|401|403|404|405|409|422|429|500|502|503)\"");

    private static final String DEPRECATED_MARK = "@Deprecated(forRemoval = true)";

    /** key = 相对仓库根的文件路径；value = 为什么不能改。 */
    private static final Map<String, String> WHITELIST = Map.of(
            "platform/backend/orgauth-common/src/main/java/com/orgauth/common/error/KernelErrorCode.java",
            "兼容旧客户端：该文件内的旧码必须带 @Deprecated(forRemoval = true)"
    );

    @Test
    void noBorrowedHttpStatusCodeLiterals() throws IOException {
        Path repo = repoRoot();
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(repo.resolve("platform/backend"))) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("target"))::iterator) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                String rel = repo.relativize(file).toString().replace('\\', '/');
                String text = String.join("\n", lines);
                int hits = 0;
                for (int i = 0; i < lines.size(); i++) {
                    Matcher m = BORROWED.matcher(lines.get(i));
                    while (m.find()) {
                        hits++;
                        if (!WHITELIST.containsKey(rel)) {
                            violations.add(rel + ":" + (i + 1) + " → " + m.group());
                        }
                    }
                }
                if (hits == 0 || !WHITELIST.containsKey(rel)) {
                    continue;
                }
                if (!text.contains(DEPRECATED_MARK)) {
                    violations.add(rel + " → 白名单文件里的旧码未标废弃（" + hits + " 处），说明它在被正常使用");
                } else if (hits > 1) {
                    violations.add(rel + " → 白名单文件里旧码超过 1 处（" + hits + " 处），不允许继续积累");
                } else {
                    System.out.println("[白名单] " + rel + " " + hits + " 处旧码（已标废弃）");
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "发现把 HTTP 状态码当业务码的字面量（不是白名单）：\n" + String.join("\n", violations));
    }

    private static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null && !Files.isDirectory(dir.resolve("platform/backend"))) {
            dir = dir.getParent();
        }
        if (dir == null) {
            throw new IllegalStateException("找不到仓库根目录（platform/backend）");
        }
        return dir;
    }
}
