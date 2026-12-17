package com.orgauth.common.branding;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 前端配置包（v1.5 P3 档 1）：默认配置与部署级 JSON 覆盖。
 */
class UiConfigServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void defaultsMatchTheLabelsThatWereHardCodedBefore() {
        UiConfig config = service(new MockEnvironment()).resolve();
        UiPageConfig role = config.pages().get("role");

        assertThat(role).isNotNull();
        assertThat(role.fields().get("role_code")).isEqualTo("角色编码");
        assertThat(role.fields().get("role_name")).isEqualTo("角色名称");
        assertThat(role.listColumns()).containsEntry("scope_type", true);
        assertThat(role.dicts().get("role_scope_type"))
                .extracting(DictItem::value)
                .containsExactly("GLOBAL", "ORG", "VIRTUAL_ORG");
    }

    @Test
    void deploymentFileOverridesLabelsColumnsAndDicts() throws IOException {
        Path file = tempDir.resolve("ui-config.json");
        Files.writeString(file, """
                {
                  "pages": {
                    "role": {
                      "fields": { "role_name": "角色（客户叫法）" },
                      "list_columns": { "scope_type": false },
                      "dicts": {
                        "role_scope_type": [
                          { "value": "GLOBAL", "label": "全球范围" },
                          { "value": "ORG", "label": "组织范围" }
                        ]
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        MockEnvironment environment = new MockEnvironment()
                .withProperty(UiConfigService.CONFIG_FILE_ENV, file.toString());
        UiPageConfig role = service(environment).resolve().pages().get("role");

        // 覆盖的字段变了，没覆盖的字段保持默认
        assertThat(role.fields().get("role_name")).isEqualTo("角色（客户叫法）");
        assertThat(role.fields().get("role_code")).isEqualTo("角色编码");
        assertThat(role.listColumns()).containsEntry("scope_type", false);
        assertThat(role.listColumns()).containsEntry("role_code", true);
        assertThat(role.dicts().get("role_scope_type"))
                .extracting(DictItem::label)
                .containsExactly("全球范围", "组织范围");
    }

    @Test
    void brokenFileFallsBackToDefaultsInsteadOfFailing() throws IOException {
        Path file = tempDir.resolve("broken.json");
        Files.writeString(file, "{not valid json", StandardCharsets.UTF_8);

        MockEnvironment environment = new MockEnvironment()
                .withProperty(UiConfigService.CONFIG_FILE_ENV, file.toString());
        UiConfig config = service(environment).resolve();

        assertThat(config.pages().get("role").fields().get("role_code")).isEqualTo("角色编码");
    }

    @Test
    void missingFileFallsBackToDefaults() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty(UiConfigService.CONFIG_FILE_ENV, tempDir.resolve("nope.json").toString());

        assertThat(service(environment).resolve().pages()).containsKey("role");
    }

    private static UiConfigService service(MockEnvironment environment) {
        return new UiConfigService(environment, new ObjectMapper());
    }
}
