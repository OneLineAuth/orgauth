package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;

/**
 * 委托关系查询（Agent 与委托）。
 *
 * <p><b>为什么不像其它 mapper 那样把 valid 轴写进 WHERE：</b>判定必须区分
 * "没有委托"和"委托过期"，两者的 reason 与处置动作不同（补授权 vs 续期）。
 * 在这里过滤 valid 轴，Java 侧就只能拿到空列表，两种情况的区别就永久丢失了。</p>
 *
 * <p><b>为什么认知轴用区间而不是 {@code = 'infinity'}：</b>与全平台的双时态口径一致
 * （{@code transaction_from <= asKnownAt < transaction_to}）。当 {@code as_known_at}
 * 缺省为 now 时，它与 {@code = 'infinity'} 等价；但审计回放要"当时我们知道的委托"，
 * 写死 infinity 会把事后补录的委托当成历史事实。</p>
 *
 * <p>{@code status <> 'ACTIVE'} 的行不返回：值域未定稿（见 V38 的表注释），
 * 判定侧只采信 ACTIVE，其它状态与"不存在"同等对待（fail-closed）。</p>
 */
@Mapper
public interface AgentDelegationMapper {

    @Select("""
            SELECT d.delegation_id       AS "delegationId",
                   d.agent_id            AS "agentId",
                   d.on_behalf_of        AS "onBehalfOf",
                   d.acting_assignment_id AS "actingAssignmentId",
                   d.granted_by          AS "grantedBy",
                   d.reason              AS "reason",
                   d.status              AS "status",
                   d.valid_from          AS "validFrom",
                   d.valid_to            AS "validTo",
                   d.transaction_from    AS "transactionFrom",
                   d.transaction_to      AS "transactionTo"
            FROM orgauth_authz.agent_delegation d
            WHERE d.tenant_id = #{tenantId}
              AND d.agent_id = #{agentId}
              AND d.on_behalf_of = #{onBehalfOf}
              AND d.status = 'ACTIVE'
              AND d.transaction_from <= #{asKnownAt}
              AND d.transaction_to    > #{asKnownAt}
            ORDER BY d.valid_from DESC, d.delegation_id
            """)
    List<AgentDelegationRow> selectCandidates(@Param("tenantId") String tenantId,
                                              @Param("agentId") String agentId,
                                              @Param("onBehalfOf") String onBehalfOf,
                                              @Param("asKnownAt") Instant asKnownAt);
}
