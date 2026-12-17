package com.orgauth.assign;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * 任职服务启动类（骨架）。
 *
 * <p>本模块当前只有分层骨架，没有业务实现。开第一个纵切时，请直接复制
 * orgauth-org 的 OrgUnit 系列（entity / mapper+XML / repository / app service / controller），
 * 保持同样的顺序：domain 先行 → infra 实现 → app 编排 → api 暴露。
 *
 * <p>特别注意 assignment 的排他约束（X01 主职唯一）：它依赖
 * {@code org_nature} 冗余列的同步协议（冻结包 N11），落地时必须用 closeAndInsert，
 * 不能 UPDATE 冗余列 —— 否则排他约束的 WHERE 条件会被绕过。
 */
@SpringBootApplication
@EnableTransactionManagement(order = 0)
@MapperScan({"com.orgauth.assign.infra", "com.orgauth.common.audit",
        "com.orgauth.common.outbox"})
public class AssignApplication {

    public static void main(String[] args) {
        SpringApplication.run(AssignApplication.class, args);
    }
}
