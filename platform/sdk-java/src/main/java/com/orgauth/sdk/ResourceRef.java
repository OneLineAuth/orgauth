package com.orgauth.sdk;

import java.util.Map;
import java.util.Objects;

/**
 * 被判定资源。契约 v2.0 §1：{@code resource.type} / {@code resource.id} /
 * {@code resource.context_attributes}。
 *
 * <p>{@code contextAttributes} 由业务方提供，OrgAuth不反查业务库：恒需 {@code org_id}；
 * {@code SELF} 场景还需 {@code owner_party_id}；维度键由维度配置声明
 * （法人维度为 {@code legal_entity_id}）。缺键在 v2 是 <b>400</b>，不再静默给 200 DENY。</p>
 */
public record ResourceRef(String type, String id, Map<String, String> contextAttributes) {

    public ResourceRef {
        Objects.requireNonNull(type, "resource.type 不能为空");
        Objects.requireNonNull(id, "resource.id 不能为空");
        if (type.isBlank()) {
            throw new IllegalArgumentException("resource.type 不能为空白");
        }
        if (id.isBlank()) {
            throw new IllegalArgumentException("resource.id 不能为空白");
        }
        contextAttributes = contextAttributes == null ? Map.of() : Map.copyOf(contextAttributes);
    }

    public ResourceRef(String type, String id) {
        this(type, id, Map.of());
    }
}
