package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 工具注册表读取（审批闸门 起被判定链路消费一次：{@code risk_level}）。
 *
 * <p><b>只读一列</b>：判定只关心"这个工具的风险级别是不是 HIGH"，不需要 {@code param_schema}
 * 或 {@code system_name}。查询越窄，越不容易在将来把"注册表变成判定依据"这件事做过头。</p>
 *
 * <p>查不到 / 未启用 → 返回 null，调用方按"不是高风险"处理（等于保持参数约束能力 的行为）。
 * 这是本仓库少见的"查不到就放行"——它成立的前提是：<b>审批是加严措施，不是安全边界</b>。
 * 真正的边界仍是 ALLOW/DENY 与隔离闸门。</p>
 */
@Mapper
public interface ToolRegistryMapper {

    @Select("""
            SELECT r.risk_level
            FROM orgauth_authz.tool_registry r
            WHERE r.tenant_id = #{tenantId}
              AND r.tool_name = #{toolName}
              AND r.is_active
            LIMIT 1
            """)
    String selectRiskLevel(@Param("tenantId") String tenantId,
                           @Param("toolName") String toolName);
}
