package com.orgauth.common.temporal;

import java.time.Instant;

/**
 * 时态常量。
 *
 * <p><b>infinity 的处理是本项目最容易埋雷的地方，这里说明取舍：</b>
 * 冻结包 N18 已把哨兵值从 {@code 9999-12-31} 改成 {@code 'infinity'::timestamptz}，
 * 原因是部分索引谓词 {@code WHERE transaction_to = '9999-12-31'} 依赖会话时区，时区一变热行判定就错。
 *
 * <p>Java 侧对应地用 {@link Instant#MAX} 作为"无限远"的内存表示：
 * 它天然满足 {@code valid_to > t}（对任何真实 t）和闭开区间语义，
 * 比自定义哨兵值更不容易在业务代码里被误判。写入/读取时的转换由
 * {@code common.temporal.mybatis.TemporalInstantTypeHandler} 负责（写 'infinity'，读到就还原成 Instant.MAX）。
 * 这就是为什么内核本身不需要知道数据库怎么表达无穷 —— 换 ORM 时只需要换一个 type handler。
 */
public final class TemporalConstants {

    /** 无限远的内存表示；{@code isAfter(任何真实时间)} 恒为 true，正好符合闭开区间。 */
    public static final Instant INFINITY = Instant.MAX;

    /** 数据库字面量；SQL 谓词里直接写死，不通过参数绑定（PG 对 timestamptz 参数化 'infinity' 的支持依赖驱动版本）。 */
    public static final String INFINITY_SQL = "infinity";

    private TemporalConstants() {
    }

    public static boolean isInfinity(Instant instant) {
        return instant != null && instant.equals(INFINITY);
    }
}
