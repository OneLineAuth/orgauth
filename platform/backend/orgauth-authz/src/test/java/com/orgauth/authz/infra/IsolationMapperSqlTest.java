package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P0-1 回归护栏（性能基线 §4.2）：
 * 判定路径的租户隔离单元数必须是 {@code isolation_unit_stat} 主键点查，
 * 不得再出现 {@code COUNT(DISTINCT isolation_unit_id)} 全表扫描。
 *
 * <p>不连数据库：只在 SQL 文本层面断言。该方法一旦被改回快照计数，
 * fast 场景会重新退化到每请求扫 1 万行，而普通单测不会报错——所以必须静态拦住。</p>
 */
class IsolationMapperSqlTest {

    @Test
    @DisplayName("P0-1 判定只点查 isolation_unit_stat，不再 COUNT(DISTINCT) 快照")
    void tenantIsolationUnitCountIsPointLookup() throws Exception {
        Method method = IsolationMapper.class.getMethod("selectTenantIsolationUnitCount", String.class);
        Select select = method.getAnnotation(Select.class);
        assertThat(select).as("必须用 @Select 注解定义，测试才能静态检查 SQL").isNotNull();

        String sql = String.join(" ", select.value()).replaceAll("\\s+", " ");

        assertThat(sql)
                .as("判定必须主键点查统计表")
                .contains("orgauth_authz.isolation_unit_stat")
                .contains("WHERE s.tenant_id = #{tenantId}")
                .doesNotContain("COUNT(DISTINCT")
                .doesNotContain("authz_org_isolation_snapshot")
                .doesNotContain("COUNT(");
    }

    @Test
    @DisplayName("P0-1 空值语义：返回 Integer，由调用侧按 0 处理")
    void tenantIsolationUnitCountReturnsNullableInteger() throws Exception {
        Method method = IsolationMapper.class.getMethod("selectTenantIsolationUnitCount", String.class);
        assertThat(method.getReturnType())
                .as("查不到必须可区分（Integer/null），不能默认成 1 或回退全表")
                .isEqualTo(Integer.class);
    }
}
