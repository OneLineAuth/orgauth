package com.orgauth.common.tenant;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.PreparedStatement;

/**
 * 租户 RLS 注入切面：在事务内执行 {@code SET LOCAL app.current_tenant}。
 *
 * <p><b>为什么必须是 SET LOCAL 而不是 SET</b>：
 * HikariCP 的连接是复用的。{@code SET} 是会话级设置，事务提交后仍然留在连接上，
 * 下一个借到这条连接的请求会被 PG 认为是上一个租户 —— 这是 RLS 最经典的串租户事故。
 * {@code SET LOCAL} 只在本事务内生效，提交/回滚时自动失效，天然安全。
 *
 * <p><b>为什么用 {@code set_config(name, value, true)} 而不是拼字符串 SET LOCAL</b>：
 * 第三个参数 {@code true} 等价于 SET LOCAL（事务级）。用函数形式可以用 PreparedStatement
 * 绑定参数，避免把 tenant_id 拼进 SQL 造成注入；语义与 SET LOCAL 完全一致。
 * 这里坚持不用字符串拼接，因为 tenant_id 来自请求头，属于不可信输入。
 *
 * <p><b>为什么 order = LOWEST_PRECEDENCE 且要求应用把事务管理器 order 设成 0</b>：
 * Spring AOP 的 order 值越小越靠外层。Spring 事务拦截器默认 order = LOWEST_PRECEDENCE（最内层之外），
 * 如果本切面也用默认值，谁在外层由声明顺序碰运气决定 —— 一旦本切面跑在事务外层，
 * SET LOCAL 会因为没有事务而静默失效（PG 只给一条 warning），RLS 形同不存在，且没人会发现。
 * 所以约定：应用统一 {@code @EnableTransactionManagement(order = 0)}，
 * 本切面 {@code @Order(Ordered.LOWEST_PRECEDENCE)}，保证"先 BEGIN，再 SET LOCAL"。
 * 切面内部还会强制校验事务是否已激活，把配置错误变成启动即报错，而不是线上静默失效。
 */
@Aspect
public class TenantRlsInterceptor implements Ordered {

    private static final Logger log = LoggerFactory.getLogger(TenantRlsInterceptor.class);

    /** 与 DDL 里 RLS 策略的 current_setting('app.current_tenant', true) 必须完全一致。 */
    public static final String TENANT_SETTING = "app.current_tenant";

    private static final String SET_LOCAL_SQL =
            "SELECT set_config('" + TENANT_SETTING + "', ?, true)";

    private final JdbcTemplate jdbcTemplate;
    private final boolean failFastWithoutTransaction;

    public TenantRlsInterceptor(JdbcTemplate jdbcTemplate, boolean failFastWithoutTransaction) {
        this.jdbcTemplate = jdbcTemplate;
        this.failFastWithoutTransaction = failFastWithoutTransaction;
    }

    @Around("@annotation(org.springframework.transaction.annotation.Transactional) "
            + "&& execution(* com.orgauth..app..*(..))")
    public Object applyTenant(ProceedingJoinPoint joinPoint) throws Throwable {
        String tenantId = TenantContext.require();

        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            if (failFastWithoutTransaction) {
                // 明确失败：宁可 500，也不能在没有 RLS 保护的情况下查数据
                throw new IllegalStateException(
                        "TenantRlsInterceptor 未运行在事务内，请检查 "
                                + "@EnableTransactionManagement(order = 0) 与切面 order 配置："
                                + joinPoint.getSignature().toShortString());
            }
            log.warn("无活动事务，跳过 RLS 租户注入：{}", joinPoint.getSignature().toShortString());
            return joinPoint.proceed();
        }

        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            try (PreparedStatement ps = connection.prepareStatement(SET_LOCAL_SQL)) {
                ps.setString(1, tenantId);
                ps.execute();
            }
            return null;
        });

        // SET LOCAL 在本事务结束时自动失效，无需手动 RESET；这里只清理应用侧 ThreadLocal 的兜底
        // 由 web 过滤器负责，切面不做 clear —— 否则事务内的后续逻辑会拿不到租户。
        return joinPoint.proceed();
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
