package com.orgauth.common.branding;

/**
 * 前端配置包里的一个字段（v1.5 P3 档 1）。
 *
 * <p>字段名与后端配置文件的 JSON 键一致：{@code fields} / {@code list_columns} / {@code dicts}。
 * 前端拿到的就是这一份结构，不允许再硬编码标签与字典。</p>
 *
 * @param fields      字段标签：{@code role_code -> 角色编码}
 * @param listColumns 列表列显隐：{@code role_code -> true}
 * @param dicts       字典项：{@code role_scope_type -> [{value,label}]}
 */
public record UiPageConfig(
        java.util.Map<String, String> fields,
        java.util.Map<String, Boolean> listColumns,
        java.util.Map<String, java.util.List<DictItem>> dicts
) {

    public UiPageConfig {
        fields = fields == null ? java.util.Map.of() : java.util.Map.copyOf(fields);
        listColumns = listColumns == null ? java.util.Map.of() : java.util.Map.copyOf(listColumns);
        dicts = dicts == null ? java.util.Map.of() : java.util.Map.copyOf(dicts);
    }
}
