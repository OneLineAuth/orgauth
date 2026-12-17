package com.orgauth.sdk;

import java.time.Instant;
import java.util.Objects;

/**
 * 判定上下文：双时点 + 授权维度。契约 v2.0 §1/§3/§5。
 *
 * <p><b>{@code dimension} 是授权口径，不是架构视图 {@code view_code}</b>：它决定
 * "数据域 + 授权主体集合 + 口径"，单值字符串。多维度租户不传该字段会被中心
 * {@code 400 TS-AUTHZ-1007} 拒绝（不回落"主维度"）。</p>
 *
 * <p>三个字段均可为空：全空即"由中心按当前时点与租户维度配置解析"，
 * 响应里的 {@code dimension} 是<b>实际生效值</b>（含回落 {@code default}），不是请求回显。</p>
 *
 * <p><b>wire 名是 snake_case，拼错会 400。</b>SDK 发出的请求体形如：</p>
 * <pre>{@code
 * {"context":{"as_of":"2024-06-01T00:00:00Z",
 *             "as_known_at":"2026-11-19T00:00:00Z",
 *             "dimension":"ORG"}}
 * }</pre>
 * <p>正确字段：{@code as_of} / {@code as_known_at} / {@code dimension}。<b>不要</b>写成
 * {@code asOf} / {@code asKnownAt}：中心对 {@code /check} 的未知字段一律 400
 * （{@code TS-COM-9001}），不会静默忽略——静默忽略会把判定时点悄悄换成 now，
 * 从而改变授权结论。使用 Java API 时无需自己拼 JSON，由 {@link OrgAuthClient} 统一序列化。</p>
 */
public record CheckContext(Instant asOf, Instant asKnownAt, String dimension) {

    // 故意不做跨字段校验：本类只负责按契约透传，合法性由中心按
    // TS-AUTHZ-1003/1004/1007/1008 判定。SDK 在这里先抛异常会让
    // "服务端可判定"的错误变成调用方难以理解的本地异常。

    /** 无时点、无维度：由中心按当前配置解析。 */
    public static CheckContext empty() {
        return new CheckContext(null, null, null);
    }

    public static CheckContext ofDimension(String dimension) {
        return new CheckContext(null, null, dimension);
    }

    public static CheckContext at(Instant asOf) {
        return new CheckContext(Objects.requireNonNull(asOf, "asOf 不能为空"), null, null);
    }

    public static CheckContext at(Instant asOf, Instant asKnownAt) {
        return new CheckContext(Objects.requireNonNull(asOf, "asOf 不能为空"),
                Objects.requireNonNull(asKnownAt, "asKnownAt 不能为空"), null);
    }

    public static CheckContext of(Instant asOf, Instant asKnownAt, String dimension) {
        return new CheckContext(asOf, asKnownAt, dimension);
    }

    public boolean hasDimension() {
        return dimension != null;
    }

    public boolean hasTimePoint() {
        return asOf != null || asKnownAt != null;
    }
}
