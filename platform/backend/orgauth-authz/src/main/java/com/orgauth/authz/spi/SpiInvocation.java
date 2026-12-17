package com.orgauth.authz.spi;

/**
 * 一次带预算的 SPI 调用结果（内核内部类型，不对外）。
 *
 * <p>{@code degraded=true} 时 {@code value} 一定是<b>收紧值</b>（由调用方传入的 fallback），
 * 而不是 null、也不是"未参与"。</p>
 *
 * @param <T>      SPI 返回值类型
 * @param value    调用结果或收紧 fallback；不会为 null
 * @param ms       耗时毫秒
 * @param degraded 是否降级
 * @param reason   降级原因；未降级为 null
 */
record SpiInvocation<T>(T value, long ms, boolean degraded, String reason) {

    static <T> SpiInvocation<T> ok(T value, long ms) {
        return new SpiInvocation<>(value, ms, false, null);
    }

    static <T> SpiInvocation<T> degraded(T fallback, long ms, String reason) {
        return new SpiInvocation<>(fallback, ms, true, reason);
    }
}
