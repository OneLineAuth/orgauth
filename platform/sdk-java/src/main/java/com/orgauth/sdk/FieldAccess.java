package com.orgauth.sdk;

/**
 * 字段级访问机制值（契约 v1.3 S3）。
 *
 * <p><b>SDK 只暴露机制，不实现算法</b>：{@code FULL} = 原值可用；
 * {@code MASKED} = 该字段需要脱敏，具体掩码/加密由数据网关负责；
 * {@code HIDDEN} = 该字段不得返回。</p>
 *
 * <p><b>未声明 = 最严</b>：{@link FieldPolicy#strict()} 的 {@code uncovered}
 * 恒为 {@code HIDDEN}，不存在"未声明即可见"的默认。</p>
 */
public enum FieldAccess {

    /** 原值可见。 */
    FULL,

    /** 需要脱敏；算法不在鉴权内核/SDK 内。 */
    MASKED,

    /** 不给。未声明字段的默认值，也是冲突时的最严值。 */
    HIDDEN;

    /**
     * 解析中心返回值：未知/空一律 {@link #HIDDEN}（Fail-closed）。
     *
     * <p>不把未知值当 {@code FULL}，也不跳过该字段——跳过等于按 uncovered 处理，
     * 而 uncovered 本来就是 HIDDEN，所以这里直接返回 HIDDEN 语义最清晰。</p>
     */
    public static FieldAccess fromWire(String raw) {
        if (raw == null || raw.isBlank()) {
            return HIDDEN;
        }
        try {
            return valueOf(raw.trim());
        } catch (IllegalArgumentException e) {
            return HIDDEN;
        }
    }
}
