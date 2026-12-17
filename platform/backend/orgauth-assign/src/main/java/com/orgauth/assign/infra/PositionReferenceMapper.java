package com.orgauth.assign.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 岗位引用校验（assign → org.position，只读）。
 *
 * <p><b>为什么必须在这里读</b>：{@code assignment.position_id} 在 V1.6 之前是"伪外键"——
 * 列名像引用，实际是自由文本（ADR-019 §1 一号风险）。写入侧必须回答三个问题：
 * 岗位存在、同租户、启用、且所属组织与任职组织一致；否则岗位授权会"配了却没人命中"，
 * 或自由文本碰巧等于某个 position_id 造成越权。</p>
 *
 * <p><b>边界</b>：该读只发生在<b>写入侧校验</b>，不进入 {@code /check}；带 tenant_id 与
 * 当前认知行条件，属 ADR-013 登记的新例外（assign → orgauth_org.position，R11）。
 * 判定路径仍只读本域快照（TD-007 / ADR-019 D6）。</p>
 */
@Mapper
public interface PositionReferenceMapper {

    @Select("""
            SELECT p.position_id   AS "positionId",
                   p.org_unit_id   AS "orgUnitId",
                   p.position_code AS "positionCode",
                   p.position_name AS "positionName",
                   p.is_active     AS "active"
              FROM orgauth_org.position p -- ADR-013 R11（已登记：assign 写入侧引用校验，禁入判定）
             WHERE p.tenant_id = #{tenantId}
               AND p.position_id = #{positionId}
               AND p.transaction_to = 'infinity'::timestamptz
               AND p.valid_to = 'infinity'::timestamptz
             LIMIT 1
            """)
    PositionRefRow findCurrentById(@Param("tenantId") String tenantId,
                                   @Param("positionId") String positionId);

    @Select("""
            SELECT p.position_id   AS "positionId",
                   p.org_unit_id   AS "orgUnitId",
                   p.position_code AS "positionCode",
                   p.position_name AS "positionName",
                   p.is_active     AS "active"
              FROM orgauth_org.position p -- ADR-013 R11（已登记：assign 导入按编码解析，禁入判定）
             WHERE p.tenant_id = #{tenantId}
               AND p.position_code = #{positionCode}
               AND p.transaction_to = 'infinity'::timestamptz
               AND p.valid_to = 'infinity'::timestamptz
             LIMIT 1
            """)
    PositionRefRow findCurrentByCode(@Param("tenantId") String tenantId,
                                     @Param("positionCode") String positionCode);
}
