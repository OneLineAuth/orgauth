package com.orgauth.authz.infra;

import com.orgauth.authz.app.ExplicitDenyMatch;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 显式拒绝规则。 */
@Mapper
public interface ExplicitDenyMapper {

    /**
     * 匹配一条生效的显式拒绝规则，返回拒绝原因；没有命中返回 null。
     *
     * <p>匹配语义见 {@link ExplicitDenyMatch}：资源类型留空=全部对象；组织留空=全公司；
     * 组织非空按<b>子树</b>匹配（请求组织是规则组织的后代）。</p>
     *
     * <p>为什么先取候选行再在 Java 里判定：
     * <ul>
     *   <li>空 org_id 必须同时兼容 NULL 与空串（历史数据两种都有）；</li>
     *   <li>子树匹配依赖组织路径快照，抽成一条独立的 EXISTS 查询才能复用 ltree 索引；</li>
     *   <li>匹配语义集中在一个纯函数里，单测覆盖"子树 / 全公司 / 停用"三条，
     *       不会出现"SQL 改了、测试看不到"的盲区。</li>
     * </ul>
     * 候选行按 is_active DESC, created_at DESC 排序：多条同时命中时取最新的一条生效规则。</p>
     */
    default String match(@Param("tenantId") String tenantId,
                         @Param("partyId") String partyId,
                         @Param("action") String action,
                         @Param("resourceType") String resourceType,
                         @Param("orgId") String orgId) {
        return ExplicitDenyMatch.match(selectCandidates(tenantId, partyId, action),
                resourceType, orgId,
                (ancestorOrgId, targetOrgId) -> existsOrgInSubtree(tenantId, ancestorOrgId, targetOrgId));
    }

    @Select("""
            SELECT deny_id, party_id, action, resource_type, org_id, reason,
                   is_active, created_at
            FROM orgauth_authz.explicit_deny_rule
            WHERE tenant_id = #{tenantId}
              AND party_id = #{partyId}
              AND action = #{action}
            ORDER BY is_active DESC, created_at DESC
            """)
    List<Map<String, Object>> selectCandidates(@Param("tenantId") String tenantId,
                                               @Param("partyId") String partyId,
                                               @Param("action") String action);

    /**
     * 请求组织是否为规则组织的后代（含自身），只查组织路径快照的当前行。
     *
     * <p>显式拒绝没有时间轴（S4：TEMPORAL 判定时用 {@code deny_not_time_aware=true}
     * 明示这一点），因此子树也按<b>当前</b>组织路径解释；历史回放不会因为组织改挂
     * 而让一条禁止规则"看起来当时不存在"。path 的 label 是 org_unit_id（ADR-009），
     * 所以用 ltree 的包含关系 {@code p.path <@ a.path}。</p>
     */
    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM orgauth_authz.authz_org_path_snapshot p
                JOIN orgauth_authz.authz_org_path_snapshot a
                  ON a.tenant_id = p.tenant_id
                 AND a.view_id   = p.view_id
                 AND a.child_id  = #{ancestorOrgId}
                 AND a.transaction_to = 'infinity'
                 AND a.valid_to       = 'infinity'
                WHERE p.tenant_id = #{tenantId}
                  AND p.child_id  = #{orgId}
                  AND p.transaction_to = 'infinity'
                  AND p.valid_to       = 'infinity'
                  AND p.path <@ a.path
            )
            """)
    boolean existsOrgInSubtree(@Param("tenantId") String tenantId,
                               @Param("ancestorOrgId") String ancestorOrgId,
                               @Param("orgId") String orgId);

    @Select("""
            SELECT deny_id, party_id, action, resource_type, org_id, reason,
                   is_active, created_at, updated_at
            FROM orgauth_authz.explicit_deny_rule
            WHERE tenant_id = #{tenantId}
            ORDER BY is_active DESC, created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> list(@Param("tenantId") String tenantId, @Param("limit") int limit);

    @Select("""
            SELECT deny_id, party_id, action, resource_type, org_id, reason,
                   is_active, created_at, updated_at
            FROM orgauth_authz.explicit_deny_rule
            WHERE tenant_id = #{tenantId} AND deny_id = #{denyId}
            """)
    Map<String, Object> find(@Param("tenantId") String tenantId, @Param("denyId") String denyId);

    @Insert("""
            INSERT INTO orgauth_authz.explicit_deny_rule
                (deny_id, tenant_id, party_id, action, resource_type, org_id,
                 reason, is_active, created_by, created_at, updated_by, updated_at)
            VALUES
                (#{denyId}, #{tenantId}, #{partyId}, #{action}, #{resourceType}, #{orgId},
                 #{reason}, #{active}, #{operator}, #{now}, #{operator}, #{now})
            """)
    int insert(@Param("denyId") String denyId,
               @Param("tenantId") String tenantId,
               @Param("partyId") String partyId,
               @Param("action") String action,
               @Param("resourceType") String resourceType,
               @Param("orgId") String orgId,
               @Param("reason") String reason,
               @Param("active") boolean active,
               @Param("operator") String operator,
               @Param("now") Instant now);

    @Update("""
            UPDATE orgauth_authz.explicit_deny_rule
            SET action = #{action}, resource_type = #{resourceType}, org_id = #{orgId},
                reason = #{reason}, is_active = #{active},
                updated_by = #{operator}, updated_at = #{now}
            WHERE tenant_id = #{tenantId} AND deny_id = #{denyId}
            """)
    int update(@Param("tenantId") String tenantId,
               @Param("denyId") String denyId,
               @Param("action") String action,
               @Param("resourceType") String resourceType,
               @Param("orgId") String orgId,
               @Param("reason") String reason,
               @Param("active") boolean active,
               @Param("operator") String operator,
               @Param("now") Instant now);

    /**
     * 停用（软删除）：只把 is_active 置 false，不物理删除，保留审计与历史。
     * 判定侧读取时即过滤，下一次 /check 立即不再生效。
     */
    @Update("""
            UPDATE orgauth_authz.explicit_deny_rule
            SET is_active = FALSE, updated_by = #{operator}, updated_at = #{now}
            WHERE tenant_id = #{tenantId} AND deny_id = #{denyId}
            """)
    int deactivate(@Param("tenantId") String tenantId,
                   @Param("denyId") String denyId,
                   @Param("operator") String operator,
                   @Param("now") Instant now);
}
