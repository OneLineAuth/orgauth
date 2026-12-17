package com.orgauth.org;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * 组织服务启动类。
 *
 * <p><b>为什么 @EnableTransactionManagement(order = 0) 是必须的：</b>
 * TenantRlsInterceptor 必须在事务内执行 SET LOCAL（否则静默失效，RLS 等于没开）。
 * Spring AOP 的 order 越小越靠外层，事务拦截器默认取 LOWEST_PRECEDENCE，
 * 若 RLS 切面也用默认值，二者内外层关系不确定。把事务管理器钉在 0，
 * RLS 切面固定在最内层，顺序就变成确定事实而不是"通常如此"。
 *
 * <p><b>为什么 @MapperScan 只扫本域的 infra：</b>
 * 规范 §3 R2：每个域独占自己的 infra 包。只扫自己的包，等于在装配层面就切断了
 * "去注入别的域的 Mapper"这种越界，而不是靠 Code Review 抓。
 */
@SpringBootApplication
@EnableTransactionManagement(order = 0)
@EnableScheduling
@MapperScan({"com.orgauth.org.infra", "com.orgauth.common.audit",
        "com.orgauth.common.outbox"})
public class OrgApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrgApplication.class, args);
    }
}
