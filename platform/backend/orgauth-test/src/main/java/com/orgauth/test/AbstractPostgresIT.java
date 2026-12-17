package com.orgauth.test;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 真 PG 集成测试基类。
 *
 * <p><b>为什么约束类测试必须打真库（规范 §6）：</b>
 * 本项目最关键的约束是 GiST 排他约束、部分索引、RLS、tstzrange 闭开语义、
 * {@code 'infinity'} 哨兵值。这些在 H2 里要么不支持，要么行为不同 ——
 * 用 H2 测出来的"通过"是假通过，上线才炸。Testcontainers 的启动成本（约 3-5 秒）
 * 换的是"约束真的生效"这件事，非常划算。
 *
 * <p>为什么做成基类而不是每处 new 容器：容器复用能显著缩短测试时间；
 * 同时统一镜像版本（postgres:16-alpine），避免"我这里能过"的漂移。
 *
 * <p>使用方式：子类加 {@code @SpringBootTest} + {@code @ActiveProfiles("it")}，
 * 并确保 Flyway 在容器上建 schema。
 */
@Testcontainers
public abstract class AbstractPostgresIT {

    @Container
    @SuppressWarnings("resource")
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("orgauth")
                    .withUsername("orgauth")
                    .withPassword("orgauth");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // RLS 保持开启：容器用户是 superuser，PG 会 BYPASS 掉 RLS，
        // 因此这里不会因为 app.current_tenant 未设置而查不到数据。
        // 若要真正测 RLS 行为，必须另建一个非 superuser 角色（TODO，见 README）。
        registry.add("orgauth.tenant.rls.enabled", () -> "true");
    }
}
