package com.orgauth.sdk;

import java.util.List;

/**
 * 字段策略（契约 v1.3 S3）。
 *
 * <p><b>这是策略，不是数据</b>：SDK 不返回、也不生成脱敏后的字段值。业务方按
 * {@link #accessOf(String)} 决定某个字段是原值、脱敏还是完全不返回；脱敏算法由
 * 数据网关/业务方实现。</p>
 *
 * <p><b>mode 只有 {@code EXPLICIT}</b>：不提供 {@code ALLOW_ALL} 捷径。未命中任何
 * 规则的字段按 {@link #uncovered()} 处理，且该值只能是 {@link FieldAccess#HIDDEN}。</p>
 *
 * <p><b>老中心不返回 {@code field_policy}</b> 时 SDK 用 {@link #strict()}：
 * 这是"未声明 = 最严"的跨版本承诺，不能因为对方版本旧就放宽为全部可见。</p>
 *
 * <p><b>匹配规则</b>：{@code field} 先精确匹配；形如 {@code prefix*} 的模式按前缀匹配；
 * 多个模式同时命中时取最严（{@code HIDDEN > MASKED > FULL}）。未命中任何模式 → HIDDEN。</p>
 */
public record FieldPolicy(String mode, List<FieldPolicyEntry> fields, FieldAccess uncovered) {

    /** 唯一支持的 mode。 */
    public static final String MODE_EXPLICIT = "EXPLICIT";

    public FieldPolicy {
        if (mode == null || mode.isBlank()) {
            mode = MODE_EXPLICIT;
        }
        if (!MODE_EXPLICIT.equals(mode)) {
            // 未知模式必须收紧为最严，不能把 ALLOW_ALL 之类的新值当"更宽松"接受。
            throw new IllegalArgumentException(
                    "不支持的 field_policy.mode：" + mode + "（只接受 EXPLICIT）");
        }
        fields = fields == null ? List.of() : List.copyOf(fields);
        uncovered = uncovered == null ? FieldAccess.HIDDEN : uncovered;
    }

    /** 未声明 = 最严：老中心缺字段 / DENY / 无规则时的唯一策略。 */
    public static FieldPolicy strict() {
        return new FieldPolicy(MODE_EXPLICIT, List.of(), FieldAccess.HIDDEN);
    }

    /**
     * 计算某字段实际可用的访问级别。
     *
     * <p>不受信输入也不放宽：{@code null}/空白字段名返回 {@link FieldAccess#HIDDEN}。
     * 命中多条模式时取最严，未命中返回 {@link #uncovered()}。</p>
     */
    public FieldAccess accessOf(String field) {
        if (field == null || field.isBlank()) {
            return FieldAccess.HIDDEN;
        }
        FieldAccess result = null;
        for (FieldPolicyEntry entry : fields) {
            if (matches(entry.field(), field)) {
                result = result == null ? entry.access() : strictest(result, entry.access());
            }
        }
        return result == null ? uncovered : result;
    }

    private static boolean matches(String pattern, String field) {
        if (pattern == null) {
            return false;
        }
        if (pattern.endsWith("*")) {
            return field.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return pattern.equals(field);
    }

    private static FieldAccess strictest(FieldAccess left, FieldAccess right) {
        if (left == FieldAccess.HIDDEN || right == FieldAccess.HIDDEN) {
            return FieldAccess.HIDDEN;
        }
        if (left == FieldAccess.MASKED || right == FieldAccess.MASKED) {
            return FieldAccess.MASKED;
        }
        return FieldAccess.FULL;
    }
}
