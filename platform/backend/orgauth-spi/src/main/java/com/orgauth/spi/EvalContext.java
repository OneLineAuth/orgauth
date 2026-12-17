package com.orgauth.spi;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 条件求值上下文（ADR-014 E4）。
 *
 * <p>只暴露扁平字符串属性：<b>不暴露 Bean、不暴露类加载器</b>，
 * 从结构上封死 SpEL 的 {@code T()} 与 Bean 引用面。求值器只允许读这里的东西。</p>
 */
public record EvalContext(
        Map<String, String> subjectAttrs,
        Map<String, String> resourceAttrs,
        Map<String, String> extFields,
        Instant now
) {

    public EvalContext {
        subjectAttrs = immutableMap(subjectAttrs);
        resourceAttrs = immutableMap(resourceAttrs);
        extFields = immutableMap(extFields);
    }

    private static Map<String, String> immutableMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
