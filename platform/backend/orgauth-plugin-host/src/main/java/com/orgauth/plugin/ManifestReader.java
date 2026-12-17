package com.orgauth.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * manifest.json 的读取与字段校验。
 *
 * <p>这一步必须发生在类加载之前：一个连 id/版本都写错的包，不应该先执行它的静态初始化。
 * 校验失败一律抛 {@link PluginLoadException}，由 {@link PluginManager} 记一条拒载。</p>
 */
final class ManifestReader {

    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern VERSION_PATTERN = Pattern.compile("\\d+(\\.\\d+)*");
    private static final Pattern CLASS_NAME_PATTERN =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ManifestReader() {
    }

    static PluginManifest read(Path manifestPath) throws PluginLoadException {
        if (!Files.isRegularFile(manifestPath)) {
            throw new PluginLoadException(PluginFailure.MANIFEST_MISSING,
                    "缺少 " + manifestPath.getFileName());
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(Files.readAllBytes(manifestPath));
        } catch (IOException | RuntimeException e) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                    "无法解析 " + manifestPath.getFileName() + "：" + e.getMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID, "manifest 顶层必须是 JSON 对象");
        }

        String id = requiredText(root, "id");
        if (!ID_PATTERN.matcher(id).matches()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                    "id 只允许字母/数字/._-，长度 1-64：" + id);
        }

        String version = requiredText(root, "version");
        if (!VERSION_PATTERN.matcher(version).matches()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                    "version 必须是数字点分版本（如 1.0.0）：" + version);
        }

        String spiContract = requiredText(root, "spiContract");
        if (!VERSION_PATTERN.matcher(spiContract).matches()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                    "spiContract 必须是数字点分版本（如 1.0）：" + spiContract);
        }

        boolean enabled = true;
        JsonNode enabledNode = root.get("enabled");
        if (enabledNode != null && !enabledNode.isNull()) {
            if (!enabledNode.isBoolean()) {
                throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                        "enabled 必须是布尔值（true/false）");
            }
            enabled = enabledNode.booleanValue();
        }

        String vendor = optionalText(root, "vendor");
        String description = optionalText(root, "description");

        List<String> implementations = readImplementations(root);
        Map<String, String> dependencies = readDependencies(root);
        Map<String, String> branding = readBranding(root);

        return new PluginManifest(id, version, spiContract, vendor, description, enabled,
                implementations, dependencies, branding);
    }

    /** 白标只认这 8 个键（与 /api/v1/system/branding 的字段一一对应），未知键静默忽略。 */
    private static final List<String> BRANDING_KEYS = List.of(
            "product_name", "logo_url", "theme_primary", "login_title",
            "login_subtitle", "footer_text", "favicon_url", "demo_notice");

    private static Map<String, String> readBranding(JsonNode root) throws PluginLoadException {
        JsonNode node = root.get("branding");
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                    "branding 必须是 {字段: 字符串} 对象");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : BRANDING_KEYS) {
            JsonNode value = node.get(key);
            if (value == null || value.isNull()) {
                continue;
            }
            if (!value.isTextual()) {
                throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                        "branding." + key + " 必须是字符串");
            }
            if (!value.textValue().isBlank()) {
                result.put(key, value.textValue().trim());
            }
        }
        return result;
    }

    private static List<String> readImplementations(JsonNode root) throws PluginLoadException {
        JsonNode node = root.get("implementations");
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                    "implementations 必须是字符串数组");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual() || !CLASS_NAME_PATTERN.matcher(item.textValue()).matches()) {
                throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                        "implementations 含非法类名：" + item);
            }
            result.add(item.textValue());
        }
        return result;
    }

    private static Map<String, String> readDependencies(JsonNode root) throws PluginLoadException {
        JsonNode node = root.get("dependencies");
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID,
                    "dependencies 必须是 {id: version} 对象");
        }
        Map<String, String> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> result.put(entry.getKey(), entry.getValue().asText()));
        return result;
    }

    private static String requiredText(JsonNode root, String field) throws PluginLoadException {
        JsonNode node = root.get(field);
        if (node == null || !node.isTextual() || node.textValue().isBlank()) {
            throw new PluginLoadException(PluginFailure.MANIFEST_INVALID, "缺少必填字段 " + field);
        }
        return node.textValue().trim();
    }

    private static String optionalText(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isTextual() ? node.textValue().trim() : "";
    }
}
