package com.orgauth.common.temporal;

/**
 * 操作人上下文（ThreadLocal）。
 *
 * <p><b>为什么需要它</b>：时态写入要把 {@code created_by / updated_by} 落库，而这两列是
 * {@code NOT NULL}。骨架阶段没有安全上下文，{@code currentActorId()} 返回 null，
 * 结果第一次真实写入就被数据库拒掉（null value in column "created_by"）。
 * 这类问题只有"真的写一次"才会暴露，编译和单测都发现不了。</p>
 *
 * <p><b>为什么兜底值是 {@link #ANONYMOUS} 而不是 "SYSTEM"</b>：
 * "SYSTEM" 在审计语义里意味着"定时任务或系统 Job 写的"，与"业务 API 但没带操作人"完全不同。
 * 用 SYSTEM 兜底会污染审计数据，让人误以为这些行是 Job 产生的。
 * 落成 ANONYMOUS 至少是诚实的——一看就知道"这条写入没带身份"，将来可以直接按值检索出来补数。</p>
 *
 * <p><b>线程模型</b>：Tomcat 线程池复用，必须在请求结束时 {@link #clear()}，
 * 否则下一个请求会沿用上一个操作人——与租户上下文是同一类事故。</p>
 */
public final class ActorContext {

    /** 未提供操作人时的兜底标识；不得用于冒充系统身份。 */
    public static final String ANONYMOUS = "ANONYMOUS";

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private ActorContext() {
    }

    public static void set(String actorId) {
        if (actorId == null || actorId.isBlank()) {
            CURRENT.remove();
        } else {
            CURRENT.set(actorId);
        }
    }

    /** 当前操作人；未设置时返回 {@link #ANONYMOUS}，绝不返回 null。 */
    public static String current() {
        String value = CURRENT.get();
        return (value == null || value.isBlank()) ? ANONYMOUS : value;
    }

    public static void clear() {
        CURRENT.remove();
    }
}
