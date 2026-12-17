package com.orgauth.plugin;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/**
 * 插件包禁止项扫描（在类加载之前执行）。
 *
 * <p>三条红线来自插件边界约束：</p>
 * <ol>
 *   <li>不得注册 Controller：识别 {@code @RestController} / {@code @Controller} 注解描述符；</li>
 *   <li>不得依赖 {@code **.infra..} / {@code **.domain..}：识别字节码常量池里的内部类名；</li>
 *   <li>不得包含 DDL：识别 {@code .class} 常量与 {@code .sql} 资源里的
 *       {@code CREATE/ALTER/DROP/TRUNCATE TABLE|INDEX|...}。</li>
 * </ol>
 *
 * <p><b>为什么扫字节码而不是源码</b>：交付物是 jar，ISV 不会给源码；只扫源码等于对真实分发物
 * 不设防。这里不引入 ASM：只解析 class 文件常量池的 UTF8 项，拿到的就是类名、注解描述符和
 * 字符串常量——比在整段二进制上跑正则可避免"长度字节紧贴关键字导致 word boundary 失效"的坑，
 * 也减少误报。</p>
 */
final class PluginContentGuard {

    private static final String REST_CONTROLLER =
            "Lorg/springframework/web/bind/annotation/RestController;";
    private static final String CONTROLLER =
            "Lorg/springframework/stereotype/Controller;";
    private static final Pattern INTERNAL_PACKAGE =
            Pattern.compile("(?:^|/)(?:infra|domain)/");
    private static final Pattern DDL = Pattern.compile(
            "(?i)\\b(CREATE|ALTER|DROP|TRUNCATE)\\s+(TABLE|INDEX|SCHEMA|DATABASE|SEQUENCE|VIEW)\\b");

    private static final long MAX_ENTRY_BYTES = 8L * 1024 * 1024;

    private PluginContentGuard() {
    }

    /**
     * @return 违规说明；空表示通过
     */
    static Optional<String> violation(Path jarPath) throws PluginLoadException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (name.endsWith(".class")) {
                    byte[] bytes = readBytes(jar, entry);
                    for (String constant : constantPoolStrings(bytes)) {
                        if (constant.contains(REST_CONTROLLER) || constant.contains(CONTROLLER)) {
                            return Optional.of("类 " + name + " 标注了 @RestController/@Controller");
                        }
                        if (INTERNAL_PACKAGE.matcher(constant).find()) {
                            return Optional.of("类 " + name + " 引用了 **.infra.. / **.domain.. 内部包");
                        }
                        if (DDL.matcher(constant).find()) {
                            return Optional.of("类 " + name + " 包含 DDL 语句");
                        }
                    }
                } else if (name.toLowerCase().endsWith(".sql")) {
                    String text = new String(readBytes(jar, entry), StandardCharsets.UTF_8);
                    if (DDL.matcher(text).find()) {
                        return Optional.of("资源 " + name + " 包含 DDL 语句");
                    }
                }
            }
            return Optional.empty();
        } catch (IOException e) {
            throw new PluginLoadException(PluginFailure.IO_ERROR,
                    "扫描 " + jarPath.getFileName() + " 失败：" + e.getMessage(), e);
        }
    }

    /**
     * 解析 class 文件常量池，返回全部 UTF8 常量。
     *
     * <p>不依赖 ASM：class 文件结构在 JVMS §4.1 固定，这里只按 tag 跳过定长项。
     * 解析失败返回空列表（该 class 之后会在类加载阶段以更明确的错误被拒）。</p>
     */
    static List<String> constantPoolStrings(byte[] classBytes) {
        List<String> constants = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(classBytes))) {
            if (in.readInt() != 0xCAFEBABE) {
                return List.of();
            }
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int count = in.readUnsignedShort();
            for (int index = 1; index < count; index++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> { // CONSTANT_Utf8
                        int length = in.readUnsignedShort();
                        byte[] value = in.readNBytes(length);
                        constants.add(new String(value, StandardCharsets.UTF_8));
                    }
                    case 3, 4 -> in.skipNBytes(4);          // Integer / Float
                    case 5, 6 -> {                          // Long / Double（占两个槽位）
                        in.skipNBytes(8);
                        index++;
                    }
                    case 7, 8, 16, 19, 20 -> in.skipNBytes(2); // Class/String/MethodType/Module/Package
                    case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4); // Field/Method/.../InvokeDynamic
                    case 15 -> in.skipNBytes(3);            // MethodHandle
                    default -> {
                        return List.of();
                    }
                }
            }
        } catch (IOException e) {
            // 非法 class 交由类加载阶段报错；禁止项扫描不先下结论。
            return List.of();
        }
        return constants;
    }

    private static byte[] readBytes(JarFile jar, JarEntry entry) throws IOException {
        if (entry.getSize() > MAX_ENTRY_BYTES) {
            throw new IOException("条目过大（" + entry.getSize() + " bytes）：" + entry.getName());
        }
        try (InputStream in = jar.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }
}
