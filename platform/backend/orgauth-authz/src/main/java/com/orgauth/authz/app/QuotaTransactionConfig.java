package com.orgauth.authz.app;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 配额扣减的事务执行器（配额）。
 *
 * <p>为什么需要它：{@code QuotaConsumeService} 里"扣减 + 写流水"必须同一事务，
 * 但那段逻辑是**私有方法**（要先做幂等回读、再决定是否扣），
 * 把 {@code @Transactional} 标在私有方法上或同类调用上都会被 Spring 代理绕过——
 * 注解看起来在，事务其实没开。用 {@link TransactionTemplate} 显式包一层，
 * 事务边界写在代码里，不依赖代理行为。</p>
 */
@Configuration
public class QuotaTransactionConfig {

    @Bean
    public QuotaConsumeService.TransactionRunner quotaTransactionRunner(
            PlatformTransactionManager transactionManager, JdbcTemplate jdbcTemplate) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        return work -> template.execute(status -> {
            // TransactionTemplate 不触发 TenantRlsInterceptor；必须在同一事务内显式 SET LOCAL
            jdbcTemplate.queryForObject("SELECT set_config('app.current_tenant', ?, true)",
                    String.class, com.orgauth.common.tenant.TenantContext.require());
            return work.get();
        });
    }
}
