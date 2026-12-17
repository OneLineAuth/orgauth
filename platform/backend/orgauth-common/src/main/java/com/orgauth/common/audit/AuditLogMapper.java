package com.orgauth.common.audit;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;

/**
 * 审计日志写入（只追加）。
 *
 * <p>注意 {@code @MapperScan} 的边界：本接口在 {@code orgauth-common}，
 * 各服务的 MapperScan 只扫自己的 infra 包，所以需要在 common 的自动配置里
 * 显式注册（见 {@code OrgAuthCommonAutoConfiguration}）。</p>
 */
@Mapper
public interface AuditLogMapper {

    @Insert("""
            INSERT INTO orgauth_core.audit_log
                (log_id, tenant_id, operator_id, action_type, entity_type, entity_id,
                 row_diff, after_snapshot, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{logId}, #{tenantId}, #{operatorId}, #{actionType}, #{entityType}, #{entityId},
                 #{rowDiff}::jsonb, #{afterSnapshot}::jsonb,
                 #{operatorId}, #{now}, #{operatorId}, #{now})
            """)
    int insert(@Param("logId") String logId,
               @Param("tenantId") String tenantId,
               @Param("operatorId") String operatorId,
               @Param("actionType") String actionType,
               @Param("entityType") String entityType,
               @Param("entityId") String entityId,
               @Param("rowDiff") String rowDiffJson,
               @Param("afterSnapshot") String afterSnapshotJson,
               @Param("now") Instant now);
}
