package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * {@code orgauth_org.org_view_definition} 的管理端 SQL。
 *
 * <p>视图是低频参考数据，不分页。读写都显式带 {@code tenant_id}，
 * 与 org_hierarchy 同口径；RLS 只是第二道闸，不作为唯一隔离手段。</p>
 */
@Mapper
public interface OrgViewMapper {

    /** 租户内全部视图；activeOnly=true 时只返回启用视图。 */
    List<Map<String, Object>> selectViews(@Param("tenantId") String tenantId,
                                          @Param("activeOnly") boolean activeOnly);

    /** 按编码取一行（含已停用）；不存在返回 null。 */
    Map<String, Object> selectViewByCode(@Param("tenantId") String tenantId,
                                         @Param("viewCode") String viewCode);

    int insertView(@Param("viewId") String viewId,
                   @Param("tenantId") String tenantId,
                   @Param("viewCode") String viewCode,
                   @Param("viewName") String viewName,
                   @Param("allowedOrgNatures") String allowedOrgNatures,
                   @Param("membershipCarrier") String membershipCarrier,
                   @Param("participatesInLegalReporting") boolean participatesInLegalReporting,
                   @Param("isActive") boolean isActive,
                   @Param("actorId") String actorId,
                   @Param("now") Instant now);

    int updateView(@Param("tenantId") String tenantId,
                   @Param("viewId") String viewId,
                   @Param("viewName") String viewName,
                   @Param("allowedOrgNatures") String allowedOrgNatures,
                   @Param("membershipCarrier") String membershipCarrier,
                   @Param("participatesInLegalReporting") boolean participatesInLegalReporting,
                   @Param("isActive") boolean isActive,
                   @Param("actorId") String actorId,
                   @Param("now") Instant now);

    /** 该视图下当前有效的组织层级行数（停用前的阻断依据）。 */
    long countCurrentNodes(@Param("tenantId") String tenantId,
                           @Param("viewId") String viewId);
}
