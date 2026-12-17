package com.orgauth.common.temporal.mybatis;

import com.orgauth.common.temporal.TemporalConstants;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Instant ↔ {@code timestamptz} 类型处理器，专门处理 PG 的 {@code 'infinity'}。
 *
 * <p><b>为什么必须自己写一个：</b>
 * MyBatis 内置的 InstantTypeHandler 会把 Instant 当 TIMESTAMP 绑定，而冻结包 N20 要求
 * 全库时态列必须是 {@code TIMESTAMP WITH TIME ZONE}（否则 tstzrange 直接报函数不存在）。
 * 更致命的是：PG 读出的 {@code 'infinity'::timestamptz} 无法转成 java.time.Instant，
 * 驱动会抛异常。于是"查当前态"这类最普通的查询会在遇到第一条历史行时炸掉 ——
 * 而在单元测试里几乎不会遇到，只会在生产的历史数据上炸。
 *
 * <p>本处理器做三件事：
 * <ol>
 *   <li>写：{@link Instant#MAX} 写成 {@code 'infinity'}，其余按 UTC 的 OffsetDateTime 绑定；</li>
 *   <li>读：'{@code infinity}' 还原成 {@link Instant#MAX}，与内存哨兵值一致；</li>
 *   <li>空值：null 原样返回，不把 null 当 0 或 EPOCH。</li>
 * </ol>
 *
 * <p>为什么它单独放在 {@code common.temporal.mybatis} 子包：
 * 内核（TemporalEntity / Builder / Guard）必须与 ORM 无关，才能"换 ORM 只换一层"。
 * ArchUnit A9 会断言 {@code ..common.temporal..} 下除本包外不得依赖 mybatis。
 */
@MappedTypes(Instant.class)
public class TemporalInstantTypeHandler extends BaseTypeHandler<Instant> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, Instant parameter, JdbcType jdbcType)
            throws SQLException {
        if (TemporalConstants.isInfinity(parameter)) {
            // Types.OTHER 让驱动把 'infinity' 交给 PG 的 timestamptz 输入函数解析
            ps.setObject(i, TemporalConstants.INFINITY_SQL, Types.OTHER);
        } else {
            ps.setObject(i, OffsetDateTime.ofInstant(parameter, ZoneOffset.UTC));
        }
    }

    @Override
    public Instant getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return toInstant(rs.getObject(columnName, OffsetDateTime.class));
    }

    @Override
    public Instant getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return toInstant(rs.getObject(columnIndex, OffsetDateTime.class));
    }

    @Override
    public Instant getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return toInstant(cs.getObject(columnIndex, OffsetDateTime.class));
    }

    private static Instant toInstant(OffsetDateTime value) {
        if (value == null) {
            return null;
        }
        // PG 的 infinity 读出来是年份极大的 OffsetDateTime，统一映射为 Instant.MAX
        if (value.getYear() >= 9999) {
            return TemporalConstants.INFINITY;
        }
        return value.toInstant();
    }
}
