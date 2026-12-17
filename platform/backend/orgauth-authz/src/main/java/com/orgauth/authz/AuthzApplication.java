package com.orgauth.authz;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * 鉴权服务启动类（骨架）。
 *
 * <p>本服务是唯一被业务系统高频同步调用的服务（/check），因此：
 * 50ms 目标靠"当前态查询走部分索引 + 不 JOIN 组织树"实现；
 * 组织数据通过 REST / spi 获取，禁止直连 org 的 schema（规范 §5）。
 */
@SpringBootApplication
@EnableTransactionManagement(order = 0)
@EnableScheduling
@MapperScan({"com.orgauth.authz.infra", "com.orgauth.common.audit",
        "com.orgauth.common.outbox"})
public class AuthzApplication {

    public static void main(String[] args) {
        SpringApplication.run(AuthzApplication.class, args);
    }
}
