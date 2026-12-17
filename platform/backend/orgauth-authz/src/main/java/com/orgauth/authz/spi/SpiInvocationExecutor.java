package com.orgauth.authz.spi;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 给单个 SPI 调用加<b>硬预算</b>（默认 50ms，可配），超时/异常一律降级为调用方给的收紧值。
 *
 * <h2>为什么用独立线程池而不是在主线程里调</h2>
 * <p>扩展是客户代码，可能死循环、可能阻塞在外部 HTTP 上。主线程无法"中途打断"一个方法调用，
 * 只有提交到线程池再 {@code Future.get(timeout)} 才能真正带回一个有界延迟。
 * 线程池用 daemon 线程 + {@code cancel(true)}：超时后不留下把 Tomcat 线程拖死的任务。</p>
 *
 * <h2>为什么"降级值"必须由调用方给</h2>
 * <p>因为四个 SPI 的收紧值不同（空集 / false / 空列表 / 拒绝）。让模板猜收紧值，
 * 迟早会出现"审批人超时 → 返回 null 被当成无限制"这类错误。收紧值在编译期就必须是确定的。</p>
 *
 * <h2>为什么没有"熔断"</h2>
 * <p>ADR-014 要求连续 5 次失败触发熔断。熔断需要按 (tenant, spi) 计数并跨请求共享状态，
 * 属于有状态的可靠性组件，与"SPI 只读无状态"是两件事；v1.3 S1 先落<b>超时 + 降级 + 审计</b>
 * （本期范围），熔断留给 S1 后续增量，接口不需要改。</p>
 */
public final class SpiInvocationExecutor implements AutoCloseable {

    /** 单个 SPI 调用的默认预算（毫秒）；ADR-014 §2「单次预算 50ms」。 */
    public static final long DEFAULT_TIMEOUT_MS = 50L;

    private final long timeoutMs;
    private final ExecutorService executor;
    private final boolean ownsExecutor;

    public SpiInvocationExecutor(long timeoutMs) {
        this(timeoutMs, Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "orgauth-spi");
            thread.setDaemon(true);
            return thread;
        }), true);
    }

    /** 测试注入固定线程池（便于断言不泄漏线程）。 */
    SpiInvocationExecutor(long timeoutMs, ExecutorService executor, boolean ownsExecutor) {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("SPI 超时预算必须为正数（毫秒）");
        }
        this.timeoutMs = timeoutMs;
        this.executor = executor;
        this.ownsExecutor = ownsExecutor;
    }

    public long timeoutMs() {
        return timeoutMs;
    }

    /**
     * 在预算内执行一次 SPI 调用。
     *
     * @param action   真实调用
     * @param fallback 失败/超时/返回 null 时使用的<b>收紧值</b>（不得为 null）
     */
    <T> SpiInvocation<T> call(Supplier<T> action, T fallback) {
        if (fallback == null) {
            throw new IllegalArgumentException("SPI 降级值不得为 null：收紧值必须显式给出");
        }
        long startedAt = System.nanoTime();
        Future<T> future;
        try {
            future = executor.submit(action::get);
        } catch (RejectedExecutionException e) {
            return SpiInvocation.degraded(fallback, elapsedMs(startedAt),
                    "REJECTED:" + e.getClass().getSimpleName());
        }
        try {
            T value = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            long elapsed = elapsedMs(startedAt);
            if (value == null) {
                // 返回 null 与超时同等级：ADR-014 要求视为失败，不得当成"没有限制"。
                return SpiInvocation.degraded(fallback, elapsed, "NULL_RESULT");
            }
            return SpiInvocation.ok(value, elapsed);
        } catch (TimeoutException e) {
            future.cancel(true);
            return SpiInvocation.degraded(fallback, elapsedMs(startedAt),
                    "TIMEOUT(" + timeoutMs + "ms)");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return SpiInvocation.degraded(fallback, elapsedMs(startedAt),
                    "EXCEPTION:" + cause.getClass().getSimpleName() + ":" + safeMessage(cause));
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return SpiInvocation.degraded(fallback, elapsedMs(startedAt), "INTERRUPTED");
        } catch (RuntimeException e) {
            // 兜底：预算组件自身出问题也不能把 /check 打挂——SPI 的可用性不得影响判定可用性。
            return SpiInvocation.degraded(fallback, elapsedMs(startedAt),
                    "EXECUTOR_ERROR:" + e.getClass().getSimpleName());
        }
    }

    private static long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private static String safeMessage(Throwable cause) {
        String message = cause.getMessage();
        if (message == null) {
            return "";
        }
        // 原因进决策日志列，必须截断：异常消息可能带超长 SQL 或凭据片段。
        return message.length() <= 200 ? message : message.substring(0, 200) + "…";
    }

    @Override
    public void close() {
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }
}
