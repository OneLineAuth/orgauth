package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 组织名称只读投影（ADR-013 R12）。
 *
 * <p><b>为什么需要它</b>：{@code authz_assignment_snapshot} 只镜像 {@code org_unit_id}。
 * 前端若用“当前视图的组织树”反查名称，一旦切到 FUNCTIONAL / 新建空视图，
 * 树里没有该节点就回落显示 {@code OU-PLANTB-MAINT} 这类编码（线上实测缺陷）。
 * 名称必须在管理侧由后端补齐，不能依赖前端当前视图。</p>
 *
 * <p><b>边界（硬约束）</b>：R12 只允许出现在<b>管理侧读路径</b>
 * （人员任职列表展示），<b>禁止出现在 {@code /check}</b> —— 判定仍然只读本 schema
 * 快照的 {@code org_unit_id}（TD-007 / ADR-013 F2）。</p>
 */
@Mapper
public interface OrgUnitLookupMapper {

    /**
     * 批量取当前认知行的组织名称。
     *
     * <p>只取 {@code valid_to} 与 {@code transaction_to} 同时为 infinity 的当前行：
     * 历史版本会让同一 id 出现多行；已撤销部门的当前行 lifecycle=DISSOLVED，
     * 但名称仍在，历史任职才显示得出名字。调用方保证 {@code orgUnitIds} 非空。</p>
     */
    @Select("""
            <script>
            SELECT o.org_unit_id AS "orgUnitId",
                   o.org_code    AS "orgCode",
                   o.org_name    AS "orgName"
              FROM orgauth_org.org_unit o -- ADR-013 R12（已登记：仅管理侧展示组织名，禁入 /check）
             WHERE o.tenant_id = #{tenantId}
               AND o.valid_to = 'infinity'::timestamptz
               AND o.transaction_to = 'infinity'::timestamptz
               AND o.org_unit_id IN
                   <foreach collection="orgUnitIds" item="id" open="(" separator="," close=")">
                       #{id}
                   </foreach>
            </script>
            """)
    List<OrgUnitNameRow> selectCurrentNames(@Param("tenantId") String tenantId,
                                            @Param("orgUnitIds") List<String> orgUnitIds);
}
