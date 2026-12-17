package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运维指标 SQL 的边界守护（无数据库也能跑）。
 *
 * <p>这里断言的不是“SQL 能跑”，而是两条会让报表静默失真的口径：</p>
 * <ol>
 *   <li>所有判定日志查询必须排除 SANDBOX，且必须写 {@code IS DISTINCT FROM}——
 *       写成 {@code <>} 会把 NULL 调用方的历史行整行丢掉；</li>
 *   <li>禁止出现 {@code orgauth_org.}：org_change_event / org_unit 属组织域，
 *       跨 schema 只读会在拆服务当天作废（规范 §5）。孤儿检测只允许读 authz 本地快照。</li>
 * </ol>
 */
class OpsMetricsMapperSqlTest {

    @Test
    @DisplayName("判定量/延迟查询：带租户、排除 SANDBOX、只读 authz schema")
    void decisionQueriesExcludeSandboxAndStayInAuthzSchema() throws Exception {
        for (String method : new String[]{"decisionBuckets", "latencyHistogram"}) {
            String sql = selectSql(method);
            assertThat(sql)
                    .as(method + " 必须按租户统计")
                    .contains("tenant_id = #{tenantId}");
            assertThat(sql)
                    .as(method + " 必须排除 SANDBOX，且不能误伤 client_id IS NULL")
                    .contains("client_id IS DISTINCT FROM 'SANDBOX'")
                    .doesNotContain("client_id <> 'SANDBOX'");
            assertThat(sql)
                    .as(method + " 不得跨到 org schema")
                    .doesNotContain("orgauth_org.");
        }
    }

    @Test
    @DisplayName("孤儿策略：复用 authz 本地快照，不 JOIN orgauth_org.org_unit")
    void orphanQueryUsesAuthzSnapshotOnly() throws Exception {
        String sql = selectSql("orphanPolicyCount");

        assertThat(sql).contains("orgauth_authz.authz_org_path_snapshot");
        assertThat(sql)
                .as("孤儿检测必须与 PermissionHealthMapper 同口径：以 authz 快照为准")
                .contains("sp.scope_rule_type = 'ORG_TREE'")
                .contains("rsp.transaction_to = 'infinity'::timestamptz")
                .doesNotContain("orgauth_org.");
        assertThat(sql).as("同一策略挂多个角色时按 policy 去重").contains("count(DISTINCT sp.policy_id)");
    }

    private static String selectSql(String methodName) {
        Method method = Arrays.stream(OpsMetricsMapper.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(methodName))
                .findFirst()
                .orElseThrow();
        Select select = method.getAnnotation(Select.class);
        if (select == null) {
            throw new AssertionError(methodName + " 缺少 @Select");
        }
        return String.join("\n", select.value());
    }
}
