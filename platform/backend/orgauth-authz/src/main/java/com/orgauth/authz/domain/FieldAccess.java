package com.orgauth.authz.domain;

/**
 * 字段级访问机制值（v1.3 S3）。
 *
 * <p><b>这是机制，不是业务语义</b>：{@code FULL} 表示原值可见，{@code MASKED} 表示
 * 这个字段需要脱敏，{@code HIDDEN} 表示不给。内核只回答"该不该给、该不该脱敏"，
 * <b>不实现</b>掩码/加密/替换算法——那是数据网关或业务方的职责。</p>
 *
 * <p><b>未声明 = 最严</b>：任何没有命中规则的字段都按 {@link #HIDDEN} 处理。
 * 这个默认值只有一个方向：收紧。不存在"未声明即可见"的回落。</p>
 *
 * <p><b>冲突取严</b>：同一字段命中多条规则时取 rank 最大的值，
 * {@code HIDDEN > MASKED > FULL}；不取并集、不按写入时间覆盖。</p>
 */
public enum FieldAccess {

    /** 原值可见。 */
    FULL(0),

    /** 需要脱敏；具体算法不属内核。 */
    MASKED(1),

    /** 不给。未声明字段的默认值，也是冲突时的最高优先级。 */
    HIDDEN(2);

    private final int strictness;

    FieldAccess(int strictness) {
        this.strictness = strictness;
    }

    /** 数值越大越严。 */
    public int strictness() {
        return strictness;
    }

    /** 取两个机制值中更严的一个（冲突合成用）。 */
    public static FieldAccess strictest(FieldAccess left, FieldAccess right) {
        if (left == null) {
            return right == null ? HIDDEN : right;
        }
        if (right == null) {
            return left;
        }
        return left.strictness >= right.strictness ? left : right;
    }

    /**
     * 数据库值 → 机制值：未知值/空值一律 {@link #HIDDEN}（Fail-closed）。
     *
     * <p>不抛异常也不跳过：一条坏规则绝不能被解释成"这条不限制"。</p>
     */
    public static FieldAccess fromStorage(String raw) {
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
