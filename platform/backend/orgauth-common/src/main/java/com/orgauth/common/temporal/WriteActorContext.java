package com.orgauth.common.temporal;

/**
 * 写入者上下文（线程级，缺省为业务 API）。
 *
 * <p>为什么不把 actor 加进 {@link TemporalRepository} 的方法签名：
 * 那会让每次业务调用都多传一个"其实恒为 BUSINESS_API"的参数，而 99% 的调用确实是业务 API。
 * 用带默认值的上下文，业务代码零感知，只有翻转 Job / 变更执行器在入口处
 * {@code WriteActorContext.runAs(SYSTEM_JOB, ...)} 显式提权。
 *
 * <p>注意：提权只能用 runAs 的 try/finally 形式，不许裸 set —— 线程池复用会把 SYSTEM_JOB
 * 泄漏给下一个普通请求，等同于给业务 API 开了系统列写权限。
 */
public final class WriteActorContext {

    private static final ThreadLocal<WriteActor> CURRENT = new ThreadLocal<>();

    private WriteActorContext() {
    }

    public static WriteActor current() {
        WriteActor actor = CURRENT.get();
        return actor == null ? WriteActor.BUSINESS_API : actor;
    }

    public static void set(WriteActor actor) {
        CURRENT.set(actor);
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static <T> T runAs(WriteActor actor, java.util.function.Supplier<T> action) {
        WriteActor previous = CURRENT.get();
        try {
            CURRENT.set(actor);
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static void runAs(WriteActor actor, Runnable action) {
        runAs(actor, () -> {
            action.run();
            return null;
        });
    }
}
