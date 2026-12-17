package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 复制角色时"只复制当前生效关系"的 SQL 静态护栏。
 *
 * <p>少写一条热行条件不会让编译失败，只会在运行期把已回收/已失效的历史版本复制到新角色，
 * 表现为"复制后权限数多于源角色"且很难在 UI 上看出来。因此直接断言注解 SQL 文本。</p>
 */
class RoleLifecycleMapperSqlTest {

    @Test
    @DisplayName("复制权限：双轴热行过滤（transaction_to + valid_to 均为 infinity）")
    void currentPermissionQueryFiltersBothTemporalAxes() throws Exception {
        String sql = selectSql("selectCurrentPermissionIds", String.class, String.class);

        assertThat(sql)
                .as("只取当前认知行，排除历史版本")
                .contains("transaction_to = 'infinity'::timestamptz")
                .as("业务上已失效但尚未闭合的行也不能复制")
                .contains("valid_to = 'infinity'::timestamptz")
                .contains("role_id = #{roleId}")
                .contains("tenant_id = #{tenantId}");
    }

    @Test
    @DisplayName("复制范围策略：同样双轴热行过滤，且保留可空 permission_id")
    void currentScopePolicyQueryFiltersBothTemporalAxes() throws Exception {
        String sql = selectSql("selectCurrentScopePolicies", String.class, String.class);

        assertThat(sql)
                .contains("transaction_to = 'infinity'::timestamptz")
                .contains("valid_to = 'infinity'::timestamptz")
                .contains("rsp.permission_id")
                .contains("role_id = #{roleId}")
                .contains("tenant_id = #{tenantId}");
    }

    private static String selectSql(String methodName, Class<?>... parameterTypes) throws Exception {
        Method method = RoleLifecycleMapper.class.getMethod(methodName, parameterTypes);
        return String.join(" ", method.getAnnotation(Select.class).value());
    }
}
