package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分配列表 / 回收 / 人员任职的 SQL 静态护栏。
 *
 * <p>这些语义只写在 SQL 里，服务层单测用 mock 拦不住：少写一个 {@code valid_to > now}
 * 会让回收后的行继续出现在默认列表；写回 {@code orgauth_org.} 会破坏 TD-007 的边界。
 * 因此直接断言注解 SQL 文本。</p>
 */
class RoleAssignmentSqlTest {

    @Test
    @DisplayName("默认列表：双轴过滤（事务轴未闭合 + 业务轴未到期），历史模式才放开")
    void defaultListFiltersClosedRows() throws Exception {
        String sql = pageSql();

        assertThat(sql)
                .contains("ra.transaction_to = 'infinity'::timestamptz")
                .contains("ra.valid_to > #{now}")
                .contains("<if test=\"!includeHistory\">")
                .contains("role_id = #{roleId}")
                .contains("tenant_id = #{tenantId}");
    }

    @Test
    @DisplayName("列表名称：party 走 core 共享表，org 名称不跨业务 schema，任职取本域快照")
    void listUsesLocalSnapshotAndSharedCoreOnly() throws Exception {
        String sql = pageSql();

        assertThat(sql)
                .contains("orgauth_authz.authz_assignment_snapshot")
                .contains("orgauth_core.party")
                .doesNotContain("orgauth_org.")
                .doesNotContain("orgauth_assign.");
    }

    /**
     * V35 / ADR-019 T4 后的载体口径：{@code carrier_type} 是<b>绑定参数</b>，列表要能按
     * ASSIGNMENT / ORG_MEMBERSHIP / POSITION 过滤，不能在 SQL 里写死单一载体。
     *
     * <p>同时钉住"只有任职载体去本域快照取 party/org"：POSITION 载体没有 party/org 快照，
     * 岗位名称由 {@code PositionLookupMapper} 在管理侧批量只读（ADR-013 R10），
     * 一旦有人把 {@code orgauth_org.position} 直接 join 进这条列表 SQL，就会把
     * 组织主数据抖动带进 authz 读路径，也越过 TD-007 的 schema 边界。</p>
     */
    @Test
    @DisplayName("V35 载体：carrier_type 走绑定参数（含 POSITION），不在 SQL 里写死")
    void carrierFilterIsBoundParameterForAllCarrierTypes() throws Exception {
        String sql = pageSql();

        assertThat(sql)
                .contains("<if test=\"carrierType != null and carrierType != ''\">")
                .contains("AND ra.carrier_type = #{carrierType}")
                // 侧连只允许对 ASSIGNMENT 生效：POSITION 无 party/org 快照，不能套同一份投影
                .contains("ON ra.carrier_type = 'ASSIGNMENT'")
                // 岗位名称走管理侧只读投影，本 SQL 不得跨 schema 直读岗位表
                .doesNotContain("orgauth_org.position");
    }

    @Test
    @DisplayName("回收：闭合双轴 + SUPERSEDED，且以 role_id + 事务轴做 CAS")
    void revokeClosesBothAxesAndScopesRole() throws Exception {
        Method method = RoleAdminMapper.class.getMethod("revokeRoleAssignment",
                String.class, String.class, String.class, java.time.Instant.class,
                java.time.Instant.class, String.class);
        String sql = String.join(" ", method.getAnnotation(Update.class).value());

        assertThat(sql)
                .contains("valid_to       = #{closedAt}")
                .contains("transaction_to = #{now}")
                .contains("record_status  = 'SUPERSEDED'")
                .contains("role_id = #{roleId}")
                .contains("transaction_to = 'infinity'::timestamptz");
    }

    @Test
    @DisplayName("人员任职：只读 authz 快照，按 assignment 去重且 asOf 过滤未开始任职")
    void partyAssignmentsReadSnapshotOnly() throws Exception {
        String sql = selectSql(PartyAssignmentMapper.class, "selectAssignmentsByParty",
                String.class, String.class, java.time.Instant.class);

        assertThat(sql)
                .contains("orgauth_authz.authz_assignment_snapshot")
                .contains("DISTINCT ON (s.assignment_id)")
                .contains("s.valid_from <= #{asOf}")
                .doesNotContain("orgauth_org.")
                .doesNotContain("orgauth_assign.");
    }

    /**
     * 列表 SQL 的方法签名必须与 {@link RoleAdminMapper#selectRoleAssignmentPage} 逐参一致。
     *
     * <p>这里用反射按类型取方法，任何一次签名变化（V35 新增了 {@code carrierType} 过滤）
     * 都会以 {@code NoSuchMethodException} 直接红，而不是让"取到的其实是另一条 SQL"悄悄通过——
     * 这是护栏本身的价值，不能改成按方法名模糊匹配。</p>
     */
    private static String pageSql() throws Exception {
        return selectSql(RoleAdminMapper.class, "selectRoleAssignmentPage",
                String.class, String.class, String.class, boolean.class,
                java.time.Instant.class, int.class, int.class);
    }

    private static String selectSql(Class<?> mapper, String methodName, Class<?>... parameterTypes)
            throws Exception {
        Method method = mapper.getMethod(methodName, parameterTypes);
        return String.join(" ", method.getAnnotation(Select.class).value());
    }
}
