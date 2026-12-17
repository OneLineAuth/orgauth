package com.orgauth.common.temporal;

import java.util.Map;

/**
 * 一段时态谓词 + 它需要的参数。
 *
 * <p>为什么把 SQL 片段和参数绑在一起返回：
 * 只返回字符串的话，调用方必须"记得"给 asOf / asKnownAt / now 赋值，漏一个就是绑定异常或全表扫。
 * 返回值对象后，参数集由 builder 决定，调用方只能照单全收 —— 少一类线上事故。
 *
 * <p>参数名与 MyBatis 的 {@code #{...}} 占位符一致，因此同一份产物既能喂给 MyBatis，
 * 也能喂给任何"命名参数"风格的 JDBC 封装（Spring NamedParameterJdbcTemplate、JPA 原生查询）。
 */
public record TemporalPredicate(String sql, Map<String, Object> params) {

    public TemporalPredicate {
        params = Map.copyOf(params);
    }

    @Override
    public String toString() {
        return sql + " params=" + params;
    }
}
