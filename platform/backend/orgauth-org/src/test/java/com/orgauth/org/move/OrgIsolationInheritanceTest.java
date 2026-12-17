package com.orgauth.org.move;

import com.orgauth.contract.org.CreateOrgUnitRequest;
import com.orgauth.contract.org.OrgUnitResponse;
import com.orgauth.org.app.OrgHierarchyAppService;
import com.orgauth.org.app.OrgUnitAppService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-015 D2 / V26 实机验证：经应用服务创建“父→子→孙”三级组织，
 * 断言子与孙继承父节点的非根隔离单元，而不是落回 ROOT。
 *
 * <p>为什么必须走服务：问题根因就是“先插 org_unit、后 attach 到 org_hierarchy”，
 * 只有经过 {@link OrgUnitAppService#create} 的 set_config 提示，
 * BEFORE INSERT 触发器才看得到父节点。直接 INSERT 测不出这条链路。</p>
 */
@EnabledIfSystemProperty(named = "orgauth.move.it", matches = "true")
class OrgIsolationInheritanceTest extends AbstractMoveIT {

    private static final String BRANCH_UNIT = "IU-BRANCH";

    @Autowired
    OrgUnitAppService orgUnitAppService;

    @Autowired
    OrgHierarchyAppService hierarchyAppService;

    @Test
    @DisplayName("ADR-015 V26：子/孙经服务创建后继承父的非根隔离单元")
    void childAndGrandchildInheritParentNonRootUnit() {
        String rootUnit = jdbc.queryForObject("""
                SELECT isolation_unit_id FROM orgauth_org.isolation_unit
                 WHERE tenant_id = ? AND is_root
                """, String.class, TENANT);

        // 1) 造一个非根隔离单元（ROOT 的子单元）
        jdbc.update("""
                INSERT INTO orgauth_org.isolation_unit
                    (isolation_unit_id, tenant_id, unit_code, unit_name,
                     parent_unit_id, path, depth, is_root, is_active)
                SELECT ?, ?, 'BRANCH', '分支单元', u.isolation_unit_id,
                       u.path || 'BRANCH'::ltree, u.depth + 1, FALSE, TRUE
                  FROM orgauth_org.isolation_unit u
                 WHERE u.tenant_id = ? AND u.is_root
                ON CONFLICT DO NOTHING
                """, BRANCH_UNIT, TENANT, TENANT);

        // 2) 把父节点 A 的当前归属迁到非根单元（模拟“父已归属某分支”）
        jdbc.update("""
                UPDATE orgauth_org.org_isolation_membership
                   SET isolation_unit_id = ?
                 WHERE tenant_id = ? AND org_unit_id = ?
                   AND transaction_to = 'infinity'::timestamptz
                """, BRANCH_UNIT, TENANT, A);

        // 3) 经服务创建子、孙；create 现在同一事务内写 org_hierarchy，
        //    不能再手工 attach（同视图重复挂载会 400/撞唯一键）。
        String childId = createViaService("INH-CHILD", "继承子节点", A);

        String grandchildId = createViaService("INH-GRAND", "继承孙节点", childId);

        // 4) 断言：父、子、孙都是非根单元，且子/孙不是 ROOT
        assertThat(currentUnitOf(A))
                .as("父节点 A 已迁到非根单元").isEqualTo(BRANCH_UNIT);
        assertThat(currentUnitOf(childId))
                .as("子节点必须继承父的非根单元").isEqualTo(BRANCH_UNIT)
                .isNotEqualTo(rootUnit);
        assertThat(currentUnitOf(grandchildId))
                .as("孙节点必须继续继承非根单元").isEqualTo(BRANCH_UNIT)
                .isNotEqualTo(rootUnit);

        assertThat(currentUnitCount(childId)).as("子节点当前归属恰为 1 行").isEqualTo(1);
        assertThat(currentUnitCount(grandchildId)).as("孙节点当前归属恰为 1 行").isEqualTo(1);
    }

    private String createViaService(String codeSuffix, String name, String parentId) {
        OrgUnitResponse response = orgUnitAppService.create(new CreateOrgUnitRequest(
                codeSuffix + "-" + System.nanoTime(),
                name,
                "EMPLOYMENT",
                parentId,
                "ADMIN",
                null,
                null,
                null));
        return response.orgUnitId();
    }

    private String currentUnitOf(String orgUnitId) {
        return jdbc.queryForObject("""
                SELECT isolation_unit_id FROM orgauth_org.org_isolation_membership
                 WHERE tenant_id = ? AND org_unit_id = ?
                   AND transaction_to = 'infinity'::timestamptz
                """, String.class, TENANT, orgUnitId);
    }

    private int currentUnitCount(String orgUnitId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM orgauth_org.org_isolation_membership
                 WHERE tenant_id = ? AND org_unit_id = ?
                   AND transaction_to = 'infinity'::timestamptz
                """, Integer.class, TENANT, orgUnitId);
    }
}
