package com.orgauth.core;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * 模块化单体启动类（party / tenant / extend / govern 四域同进程）。
 *
 * <p><b>为什么一个进程里还要分域包：</b>
 * 规范 §3 的 R1-R5 就是为了让这个进程将来能"原地拆成 4 个服务"。
 * 拆分的成本几乎全部来自"域之间偷偷互相引用"（直接注入对方 Mapper、跨域 JOIN）。
 * 这些在编译期是合法的，只能靠 ArchUnit A5 + 代码结构约束。
 *
 * <p><b>为什么 MapperScan 只扫 core 自己的 infra：</b>
 * 与 org 服务同理：装配层面切断跨域注入。core 需要 org 的数据必须走 spi + Feign/REST。
 */
@SpringBootApplication
@EnableTransactionManagement(order = 0)
// 必须限定 annotationClass：否则 MapperScan 会把这个包里所有接口（含 spi）都注册成 Mapper
@MapperScan(basePackages = "com.orgauth.core", annotationClass = Mapper.class)
public class CoreApplication {

    public static void main(String[] args) {
        SpringApplication.run(CoreApplication.class, args);
    }
}
