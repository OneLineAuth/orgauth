package com.orgauth.authz.app;

/**
 * 判定调用方上下文（ThreadLocal），写 {@code authz_decision_log.client_id} 用。
 *
 * <p><b>三态互斥</b>（V22 列注释）：{@code null}=未登记调用方（历史行/取不到凭据名）；
 * {@link #SANDBOX}=控制台沙箱；其他=API Key 的归属名。不要把 {@code created_by}
 * （写入服务名）混进来——那是"谁写的日志"，不是"谁发起的判定"。</p>
 *
 * <p><b>为什么必须 clear</b>：Tomcat 复用线程，漏清一次就会把上一个调用方的
 * {@code client_id} 记到下一个调用方头上，北极星指标直接串号。清理放在
 * {@code DecisionCallerFilter} 的 finally 里，与 TenantContext 同一生命周期。</p>
 */
public final class CallerContext {

    /** 控制台沙箱固定标识；真实凭据名不得占用（W1-2 决议附条件 1）。 */
    public static final String SANDBOX = "SANDBOX";

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private CallerContext() {
    }

    /** 三态之一：null 表示取不到调用方；不做默认值兜底，避免污染统计。 */
    public static void set(String clientId) {
        if (clientId == null || clientId.isBlank()) {
            CURRENT.remove();
        } else {
            CURRENT.set(clientId);
        }
    }

    /** 当前调用方；未设置返回 null（不是 ANONYMOUS——client_id 允许 NULL 且统计要单列）。 */
    public static String current() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
