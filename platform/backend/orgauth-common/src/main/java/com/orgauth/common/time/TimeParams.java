package com.orgauth.common.time;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * 时态查询参数的解析工具：把 HTTP 传来的字符串安全地转成 Instant。
 *
 * <p>为什么不用 Spring 的自动类型转换：{@code Instant} 的默认转换只认 ISO-8601 带时区的写法，
 * 而冻结包 §8.2 的 as_of 语义允许"只给日期"（如 2024-06-01 表示当天 00:00Z）。
 * 自己解析可以同时支持两种写法，并把格式错误变成 400 而不是 500。
 */
public final class TimeParams {

    private TimeParams() {
    }

    /** null / 空白 → null（表示"不传"，由 TemporalQuery 决定缺省语义）。 */
    public static Instant parseOptional(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parse(raw);
    }

    public static Instant parse(String raw) {
        String value = raw.trim();
        try {
            // 纯日期：按 UTC 当日零点解释，避免依赖服务器默认时区
            if (value.length() == 10 && value.charAt(4) == '-') {
                return LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC);
            }
            return Instant.parse(value);
        } catch (RuntimeException ex) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "时间参数格式应为 ISO-8601（2024-06-01T00:00:00Z）或日期（2024-06-01）：" + raw, ex);
        }
    }
}
