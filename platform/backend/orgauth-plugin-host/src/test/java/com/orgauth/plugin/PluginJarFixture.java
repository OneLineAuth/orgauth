package com.orgauth.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * 测试辅助：把测试 classpath 上的类打成"插件 jar"，模拟 ISV 交付物。
 *
 * <p>用真实 jar 而不是 mock ClassLoader：ClassLoader/禁止项扫描/ServiceLoader 的行为
 * 只有在真实 jar 上才有意义。</p>
 */
final class PluginJarFixture {

    private PluginJarFixture() {
    }

    static Path createPlugin(Path pluginsRoot,
                             String dirName,
                             String manifestJson,
                             Map<String, String> serviceFiles,
                             Class<?>... classes) throws IOException {
        Path dir = pluginsRoot.resolve(dirName);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), manifestJson, StandardCharsets.UTF_8);

        Path jar = dir.resolve("plugin.jar");
        try (OutputStream fileOut = Files.newOutputStream(jar);
             JarOutputStream out = new JarOutputStream(fileOut)) {
            for (Class<?> type : classes) {
                addClass(out, type);
            }
            for (Map.Entry<String, String> service : serviceFiles.entrySet()) {
                out.putNextEntry(new JarEntry("META-INF/services/" + service.getKey()));
                out.write(service.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return dir;
    }

    static Path createPlugin(Path pluginsRoot,
                             String dirName,
                             String manifestJson,
                             Class<?>... classes) throws IOException {
        return createPlugin(pluginsRoot, dirName, manifestJson, Map.of(), classes);
    }

    static String manifest(String id, String version, String contract, boolean enabled,
                           String... implementations) {
        StringBuilder json = new StringBuilder();
        json.append("{\n")
                .append("  \"id\": \"").append(id).append("\",\n")
                .append("  \"version\": \"").append(version).append("\",\n")
                .append("  \"spiContract\": \"").append(contract).append("\",\n")
                .append("  \"vendor\": \"demo-vendor\",\n")
                .append("  \"description\": \"test plugin\",\n")
                .append("  \"enabled\": ").append(enabled);
        if (implementations.length > 0) {
            json.append(",\n  \"implementations\": [");
            for (int i = 0; i < implementations.length; i++) {
                if (i > 0) {
                    json.append(", ");
                }
                json.append('"').append(implementations[i]).append('"');
            }
            json.append(']');
        }
        json.append("\n}\n");
        return json.toString();
    }

    private static void addClass(JarOutputStream out, Class<?> type) throws IOException {
        String entryName = type.getName().replace('.', '/') + ".class";
        out.putNextEntry(new JarEntry(entryName));
        try (InputStream in = type.getResourceAsStream("/" + entryName)) {
            if (in == null) {
                throw new IOException("测试类不在 classpath 上：" + type.getName());
            }
            out.write(in.readAllBytes());
        }
        out.closeEntry();
    }
}
