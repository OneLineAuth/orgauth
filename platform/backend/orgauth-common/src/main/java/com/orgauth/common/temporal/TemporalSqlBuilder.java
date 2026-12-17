package com.orgauth.common.temporal;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 双时态谓词生成器：三场景查询条件 + 逆操作（区间重叠）谓词。
 *
 * <p><b>这是全项目唯一允许"拼时态 SQL"的地方。</b>冻结包 §8 已把谓词写成规范，
 * 本类只是把规范翻译成常量与方法：任何人想写 as_of 查询，都必须经过这里。
 * 好处是"闭开区间"只有一个实现，测试只需要打这一处；坏处是 XML 里会出现一份等价谓词
 * （MyBatis 的 {@code <sql>} 片段无法在运行期由 Java 生成），因此配套
 * {@code orgauth-org} 的 SQL 一致性测试会断言 XML 中的比较符号与这里完全一致。
 *
 * <p><b>三条硬规则（写错任何一条，历史数据就不可信）：</b>
 * <ol>
 *   <li>valid 轴用 {@code from <= t AND to > t}，绝不写成 {@code >=} 或 {@code <}；
 *       t 恰好等于 to 时必须不命中（冻结包 §8.3 断言 A1）。</li>
 *   <li>tx 轴同理，且当前态查询必须锚定 {@code transaction_to = 'infinity'}，
 *       不能用 {@code transaction_to > now()} —— 前者走部分索引，后者会让热行判定依赖时钟精度。</li>
 *   <li>只传 as_known_at 是非法组合，校验在 {@link TemporalQuery} 构造器里，这里不再重复。</li>
 * </ol>
 */
public final class TemporalSqlBuilder {

    /** 当前态（都不传）：现在是什么样。 */
    public static final String CURRENT_STATE_PREDICATE =
            "valid_from <= #{now} AND valid_to > #{now} AND transaction_to = 'infinity'";

    /** 业务时点（只传 as_of）：那天业务上是什么样，按最新认知。 */
    public static final String AS_OF_PREDICATE =
            "valid_from <= #{asOf} AND valid_to > #{asOf} AND transaction_to = 'infinity'";

    /** 审计举证（as_of + as_known_at）：那天业务上是什么样，且在 T 时刻我们是怎么认为的。 */
    public static final String AS_OF_AS_KNOWN_AT_PREDICATE =
            "valid_from <= #{asOf} AND valid_to > #{asOf} "
                    + "AND transaction_from <= #{asKnownAt} AND transaction_to > #{asKnownAt}";

    /** 热行判定：当前认识下未被闭合。 */
    public static final String HOT_ROW_PREDICATE = "transaction_to = 'infinity'";

    /** 闭环 UPDATE 允许触碰的列集合（唯一合法的 UPDATE 形态）。 */
    public static final java.util.Set<String> CLOSURE_COLUMNS =
            java.util.Set.of("valid_to", "transaction_to", "record_status", "updated_at", "updated_by");

    private TemporalSqlBuilder() {
    }

    public static String currentState() {
        return CURRENT_STATE_PREDICATE;
    }

    public static String asOf() {
        return AS_OF_PREDICATE;
    }

    public static String asOfAsKnownAt() {
        return AS_OF_AS_KNOWN_AT_PREDICATE;
    }

    /**
     * 带表别名的版本，供 JOIN 场景使用（例如组织树重建时 org_unit u JOIN org_hierarchy h）。
     *
     * @param alias 表别名，如 "u"；传 null 或空串表示不加前缀
     */
    public static String currentState(String alias) {
        return alias(currentState(), alias);
    }

    public static String asOf(String alias) {
        return alias(asOf(), alias);
    }

    public static String asOfAsKnownAt(String alias) {
        return alias(asOfAsKnownAt(), alias);
    }

    /**
     * 按查询对象生成谓词（无别名）。
     *
     * <p>注意：三场景里只有 asOf 有值是常态；asOf 为空等价于"asOf = now"，
     * 因此当前态谓词使用 {@code #{now}}，避免调用方为了查当前态而伪造一个 asOf。
     */
    public static TemporalPredicate build(TemporalQuery query) {
        return build(query, null);
    }

    public static TemporalPredicate build(TemporalQuery query, String alias) {
        Map<String, Object> params = new LinkedHashMap<>();
        String sql;
        if (query.hasAsKnownAt()) {
            sql = asOfAsKnownAt(alias);
            params.put("asOf", query.asOf());
            params.put("asKnownAt", query.asKnownAt());
        } else if (query.hasAsOf()) {
            sql = asOf(alias);
            params.put("asOf", query.asOf());
        } else {
            sql = currentState(alias);
            params.put("now", query.now());
        }
        return new TemporalPredicate(sql, params);
    }

    /**
     * 区间重叠谓词：用于写前自检（"新版本区间是否与既有热行冲突"）。
     *
     * <p>真正的兜底是 PG 的 GiST 排他约束（冻结包 §6），但那要等到 Gate 1 才建。
     * 应用层先用这条做快速失败，给出可读的业务错误，而不是等数据库抛 constraint violation。
     */
    public static String overlapWithRange(String alias) {
        return "tstzrange(" + col(alias, "valid_from") + ", " + col(alias, "valid_to") + ") "
                + "&& tstzrange(#{rangeFrom}::timestamptz, #{rangeTo}::timestamptz)";
    }

    private static String alias(String predicate, String alias) {
        if (alias == null || alias.isBlank()) {
            return predicate;
        }
        // 只替换列名出现的位置，避免误伤字符串字面量；本类谓词结构固定，按列名逐个替换是安全的
        String prefix = alias.trim();
        return predicate
                .replace("valid_from", prefix + ".valid_from")
                .replace("valid_to", prefix + ".valid_to")
                .replace("transaction_from", prefix + ".transaction_from")
                .replace("transaction_to", prefix + ".transaction_to");
    }

    private static String col(String alias, String column) {
        return (alias == null || alias.isBlank()) ? column : alias.trim() + "." + column;
    }
}
