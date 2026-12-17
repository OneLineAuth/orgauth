package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 岗位名称/启用态只读投影（ADR-013 R10）。
 *
 * <p><b>为什么需要它</b>：{@code authz_assignment_snapshot} 只镜像 {@code position_id}，
 * 名称在 org 域；管理端分配列表、人员任职列表要显示真实岗位名，不能靠前端补文案，
 * 也不能把 {@code positionName} 硬编码成 null。</p>
 *
 * <p><b>边界（硬约束）</b>：R10 只允许出现在<b>管理侧读路径</b>（分配列表、影响预览、
 * 保存 POSITION 授权时的存在/启用校验），<b>禁止出现在 {@code /check}</b>。
 * 判定路径读岗位只能走本 schema 的 {@code authz_assignment_snapshot.position_id}
 * （TD-007 / ADR-019 D6），否则组织主数据抖动会被带进 50ms 热路径，且违反 ADR-013 F2。</p>
 */
@Mapper
public interface PositionLookupMapper {

    /**
     * 批量取当前认知行的岗位名称。
     *
     * <p>只取 {@code transaction_to='infinity'} 的当前行；历史版本不参与管理端展示。
     * 调用方保证 {@code positionIds} 非空（空集合不发起查询）。</p>
     */
    @Select("""
            <script>
            SELECT p.position_id   AS "positionId",
                   p.position_code AS "positionCode",
                   p.position_name AS "positionName",
                   p.org_unit_id   AS "orgUnitId"
              FROM orgauth_org.position p -- ADR-013 R10（已登记：仅管理侧展示，禁入 /check）
             WHERE p.tenant_id = #{tenantId}
               AND p.transaction_to = 'infinity'::timestamptz
               AND p.position_id IN
                   <foreach collection="positionIds" item="id" open="(" separator="," close=")">
                       #{id}
                   </foreach>
            </script>
            """)
    List<PositionNameRow> selectCurrentNames(@Param("tenantId") String tenantId,
                                             @Param("positionIds") List<String> positionIds);

    /**
     * 保存 POSITION 授权前校验岗位存在 / 同租户 / 启用（ADR-019 T4，管理侧）。
     *
     * <p>返回 null 表示不存在；{@code isActive=false} 表示已停用，两种情况都必须 400，
     * 不能把一条指向停用岗位的授权写进判定事实表。</p>
     */
    @Select("""
            SELECT p.position_id   AS "positionId",
                   p.position_name AS "positionName",
                   p.org_unit_id   AS "orgUnitId",
                   p.is_active     AS "active"
              FROM orgauth_org.position p -- ADR-013 R10（已登记：仅管理侧校验，禁入 /check）
             WHERE p.tenant_id = #{tenantId}
               AND p.position_id = #{positionId}
               AND p.transaction_to = 'infinity'::timestamptz
             ORDER BY p.version_no DESC
             LIMIT 1
            """)
    PositionRefLookupRow selectCurrentById(@Param("tenantId") String tenantId,
                                           @Param("positionId") String positionId);
}
