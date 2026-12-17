package com.orgauth.authz.app;

import com.orgauth.authz.domain.FieldAccess;
import com.orgauth.authz.infra.FieldAccessRuleRow;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 字段级访问策略合成（v1.3 S3）。
 *
 * <p><b>内核只做三件事</b>：读取规则、按机制值合成、回带策略。
 * 不做掩码/加密/替换，不解释字段的业务含义，也不内置任何字段名。</p>
 *
 * <p><b>未声明 = 最严</b>：没有规则、规则集合为空、或者规则本身不可解析，结果都是
 * {@code EXPLICIT + fields=[] + uncovered=HIDDEN}。不存在"默认全部可见"的回落。</p>
 *
 * <p><b>冲突取严</b>：同一个 {@code field_pattern} 命中多条规则时取
 * {@code HIDDEN > MASKED > FULL}，与写入顺序、角色顺序无关。输出按 field 排序，
 * 保证同一组规则总是得到同一个响应（便于缓存与审计对账）。</p>
 *
 * <p><b>与其它维度互不干扰</b>：本类不读也不改 row_filters / collection / 时间窗；
 * 调用方把它们各自的结论原样保留，只把这里的返回值放进 {@code field_policy}。</p>
 */
public final class FieldPolicyResolver {

    private FieldPolicyResolver() {
    }

    /** 未声明 / DENY 时的唯一策略：最严全集。 */
    public static CheckDtos.FieldPolicy strict() {
        return CheckDtos.FieldPolicy.strict();
    }

    /**
     * 把命中的规则合成为响应里的 {@code field_policy}。
     *
     * @param rules 命中的规则行；{@code null} 或空表示"没有任何声明"
     */
    public static CheckDtos.FieldPolicy resolve(List<FieldAccessRuleRow> rules) {
        if (rules == null || rules.isEmpty()) {
            return strict();
        }
        // TreeMap：输出按 field 字典序，避免规则行顺序影响响应内容。
        Map<String, FieldAccess> strictest = new TreeMap<>();
        for (FieldAccessRuleRow rule : rules) {
            if (rule == null) {
                continue;
            }
            String field = rule.getFieldPattern();
            if (field == null || field.isBlank()) {
                // 空字段名不表达任何可执行语义；跳过而不是当成"全部字段"。
                continue;
            }
            FieldAccess access = FieldAccess.fromStorage(rule.getAccess());
            strictest.merge(field, access, FieldAccess::strictest);
        }
        if (strictest.isEmpty()) {
            return strict();
        }
        Map<String, CheckDtos.FieldAccessEntry> entries = new LinkedHashMap<>();
        for (Map.Entry<String, FieldAccess> entry : strictest.entrySet()) {
            entries.put(entry.getKey(), new CheckDtos.FieldAccessEntry(entry.getKey(), entry.getValue()));
        }
        return new CheckDtos.FieldPolicy(CheckDtos.FieldPolicy.MODE_EXPLICIT,
                List.copyOf(entries.values()), FieldAccess.HIDDEN);
    }
}
