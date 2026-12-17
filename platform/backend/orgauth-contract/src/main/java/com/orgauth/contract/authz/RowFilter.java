package com.orgauth.contract.authz;

/**
 * 行级过滤条件（判定结果下推给业务方 SQL）—— 契约 §7。
 *
 * <p>value 用 Object 而不是 String：IN 是数组、EQ 是标量、ALL 是 null。
 * 用 String 会逼调用方自己解析 JSON，等于把类型安全丢给最下游。
 *
 * <p>构造时做一次自检是刻意的：ALL 与"空数组"的歧义历史上有过越权事故，
 * 让非法组合在创建对象时就炸，比在 SQL 拼接处炸安全得多。
 */
public record RowFilter(String field, RowFilterOp op, Object value) {

    public RowFilter {
        if (op == null) {
            throw new IllegalArgumentException("op 不能为空");
        }
        if (op == RowFilterOp.ALL && value != null) {
            throw new IllegalArgumentException("op=ALL 时 value 必须为 null（契约 §7）");
        }
        if (op != RowFilterOp.ALL && (field == null || field.isBlank())) {
            throw new IllegalArgumentException("op=" + op + " 时 field 不能为空");
        }
    }

    /** 契约 §7 规定的"不限制"唯一写法。 */
    public static RowFilter all() {
        return new RowFilter("*", RowFilterOp.ALL, null);
    }

    /** ADR-015 D8：按隔离单元过滤，{@code value} 为 isolation_unit_id。 */
    public static RowFilter isolation(String unitId) {
        if (unitId == null || unitId.isBlank()) {
            throw new IllegalArgumentException("op=ISOLATION 时 value（isolation_unit_id）不能为空");
        }
        return new RowFilter("org_id", RowFilterOp.ISOLATION, unitId);
    }

    public boolean isUnrestricted() {
        return op == RowFilterOp.ALL;
    }
}
