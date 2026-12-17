package com.orgauth.common.branding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 前端配置包解析（v1.5 P3 档 1）。
 *
 * <p><b>配置来源</b>：内置默认值 + 可选的部署级 JSON 文件
 * （{@code orgauth.ui.config-file} / {@code ORGAUTH_UI_CONFIG_FILE}）。
 * 文件里的 page / fields / list_columns / dicts 逐层覆盖默认值；
 * 文件缺失或格式错误只告警，返回默认配置——配置写错不能把控制台打成白屏。</p>
 *
 * <p><b>为什么用 JSON 文件而不是数据库</b>：本版明确不改表结构（verify.sql 不动），
 * 而"字段标签/列显隐/字典"属于部署配置。放文件里，运维改完重启即可，ISV 也不用碰源码。</p>
 *
 * <p>返回结构固定为 {@code {pages: {role: {...}}}}，key 用 snake_case 与接口一致。</p>
 */
public class UiConfigService {

    public static final String CONFIG_FILE_ENV = "ORGAUTH_UI_CONFIG_FILE";
    public static final String CONFIG_FILE_PROPERTY = "orgauth.ui.config-file";

    /** 批量导入开关（B-11）。默认关闭：未显式开启时入口隐藏、接口 403。 */
    public static final String FEATURE_BULK_IMPORT = "bulk_import_enabled";
    public static final String BULK_IMPORT_PROPERTY = "orgauth.features.bulk-import-enabled";
    public static final String BULK_IMPORT_ENV = "ORGAUTH_BULK_IMPORT_ENABLED";

    private static final Logger log = LoggerFactory.getLogger(UiConfigService.class);

    private final Environment environment;
    private final ObjectMapper objectMapper;

    public UiConfigService(Environment environment, ObjectMapper objectMapper) {
        this.environment = environment;
        this.objectMapper = objectMapper;
    }

    public UiConfig resolve() {
        UiConfig defaults = defaults();
        // 功能开关优先级：部署配置 > 内置默认。批量导入默认 false，
        // 即使 UI 配置文件里写了 true，也要同时把部署开关打开才生效（有意为之的双人闸门）。
        Map<String, Boolean> features = new LinkedHashMap<>(defaults.features());
        features.put(FEATURE_BULK_IMPORT, bulkImportEnabled());
        UiConfig effective = new UiConfig(defaults.pages(), features);

        Path file = configFile();
        if (file == null) {
            return effective;
        }
        if (!Files.isRegularFile(file)) {
            log.warn("[ui-config] 配置文件不存在：{}，使用内置默认配置", file);
            return effective;
        }
        try {
            JsonNode root = objectMapper.readTree(Files.readAllBytes(file));
            return merge(effective, root);
        } catch (IOException | RuntimeException e) {
            log.warn("[ui-config] 配置文件无法解析：{}（{}），使用内置默认配置", file, e.getMessage());
            return effective;
        }
    }

    /** 批量导入是否开放（部署级）。 */
    private boolean bulkImportEnabled() {
        if (environment == null) {
            return false;
        }
        String raw = environment.getProperty(BULK_IMPORT_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(BULK_IMPORT_ENV);
        }
        return raw != null && Boolean.parseBoolean(raw.trim());
    }

    /** 角色页的出厂配置：与改造前写死在 RoleView.vue 里的标签/字典逐字一致。 */
    public static UiConfig defaults() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("role_code", "角色编码");
        fields.put("role_name", "角色名称");
        fields.put("scope_type", "范围类型");

        Map<String, Boolean> columns = new LinkedHashMap<>();
        columns.put("role_code", true);
        columns.put("role_name", true);
        columns.put("scope_type", true);
        columns.put("is_active", true);

        Map<String, List<DictItem>> dicts = new LinkedHashMap<>();
        dicts.put("role_scope_type", List.of(
                new DictItem("GLOBAL", "GLOBAL · 全局"),
                new DictItem("ORG", "ORG · 组织"),
                new DictItem("VIRTUAL_ORG", "VIRTUAL_ORG · 虚拟组织")));
        dicts.put("data_scope", List.of(
                new DictItem("ORG_TREE", "本组织及下级"),
                new DictItem("SELF", "仅本人"),
                new DictItem("ALL", "全部"),
                new DictItem("CUSTOM_EXPRESSION", "自定义表达式"),
                new DictItem("COLLECTION", "集合")));

        Map<String, UiPageConfig> pages = new LinkedHashMap<>();
        pages.put("role", new UiPageConfig(fields, columns, dicts));

        Map<String, Boolean> features = new LinkedHashMap<>();
        // B-11：稳定性未验证前默认关闭；打开方式见 BULK_IMPORT_PROPERTY。
        features.put(FEATURE_BULK_IMPORT, false);
        return new UiConfig(pages, features);
    }

    private Path configFile() {
        String configured = environment == null ? null : environment.getProperty(CONFIG_FILE_ENV);
        if (configured == null || configured.isBlank()) {
            configured = environment == null ? null : environment.getProperty(CONFIG_FILE_PROPERTY);
        }
        if (configured == null || configured.isBlank()) {
            return null;
        }
        try {
            return Path.of(configured.trim());
        } catch (RuntimeException e) {
            log.warn("[ui-config] {}={} 不是合法路径，使用内置默认配置", CONFIG_FILE_PROPERTY, configured);
            return null;
        }
    }

    private static UiConfig merge(UiConfig defaults, JsonNode root) {
        if (root == null || !root.isObject()) {
            return defaults;
        }
        JsonNode pagesNode = root.get("pages");
        if (pagesNode == null || !pagesNode.isObject()) {
            return defaults;
        }
        Map<String, UiPageConfig> pages = new LinkedHashMap<>(defaults.pages());
        pagesNode.fields().forEachRemaining(entry -> {
            UiPageConfig base = pages.getOrDefault(entry.getKey(),
                    new UiPageConfig(Map.of(), Map.of(), Map.of()));
            pages.put(entry.getKey(), mergePage(base, entry.getValue()));
        });
        // features 是部署级开关，不从 UI 配置文件读取：文件只描述展示元数据。
        return new UiConfig(pages, defaults.features());
    }

    private static UiPageConfig mergePage(UiPageConfig base, JsonNode node) {
        if (node == null || !node.isObject()) {
            return base;
        }
        Map<String, String> fields = new LinkedHashMap<>(base.fields());
        readTextMap(node.get("fields"), fields);

        Map<String, Boolean> columns = new LinkedHashMap<>(base.listColumns());
        readBooleanMap(node.get("list_columns"), columns);

        Map<String, List<DictItem>> dicts = new LinkedHashMap<>(base.dicts());
        JsonNode dictsNode = node.get("dicts");
        if (dictsNode != null && dictsNode.isObject()) {
            dictsNode.fields().forEachRemaining(entry -> {
                JsonNode items = entry.getValue();
                if (!items.isArray()) {
                    return;
                }
                List<DictItem> list = new ArrayList<>();
                for (JsonNode item : items) {
                    String value = text(item.get("value"));
                    String label = text(item.get("label"));
                    if (value != null && label != null) {
                        list.add(new DictItem(value, label));
                    }
                }
                dicts.put(entry.getKey(), List.copyOf(list));
            });
        }
        return new UiPageConfig(fields, columns, dicts);
    }

    private static void readTextMap(JsonNode node, Map<String, String> target) {
        if (node == null || !node.isObject()) {
            return;
        }
        node.fields().forEachRemaining(entry -> {
            String value = text(entry.getValue());
            if (value != null) {
                target.put(entry.getKey(), value);
            }
        });
    }

    private static void readBooleanMap(JsonNode node, Map<String, Boolean> target) {
        if (node == null || !node.isObject()) {
            return;
        }
        node.fields().forEachRemaining(entry -> {
            if (entry.getValue().isBoolean()) {
                target.put(entry.getKey(), entry.getValue().booleanValue());
            }
        });
    }

    private static String text(JsonNode node) {
        return node != null && node.isTextual() && !node.textValue().isBlank()
                ? node.textValue().trim() : null;
    }
}
