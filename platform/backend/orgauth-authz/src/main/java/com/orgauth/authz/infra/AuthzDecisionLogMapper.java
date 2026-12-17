package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;

/**
 * 鉴权决策日志（只追加，不更新不删除——冻结包 §3.2）。
 *
 * <p><b>为什么这张表是平台的核心资产</b>：它回答"某人在某时点是否被允许看某条数据"。
 * 没有它，`/check` 只是"当场给出一个答案"，出事之后无法复盘——而复盘正是审计场景的全部意义。</p>
 *
 * <p><b>为什么整包存 JSON 而不是拆字段</b>：DDL 只给了 {@code request_payload jsonb} 一个承载字段。
 * 拆字段虽然查起来方便，但每次契约调整（加个 context 属性、换个 row_filter 结构）都要改表；
 * 而决策日志的保留周期很长，表结构必须稳定。需要索引的少数维度（decision/party/时间）已经单列。</p>
 *
 * <p><b>V22 新增的 5 列是例外，必须单列</b>：{@code client_id} / {@code decision_path} /
 * {@code action_code} 要参与统计与分组，{@code as_of} / {@code as_known_at} 是判定复现的输入。
 * 它们写的是<b>填充后的实际值</b>（缺省轴填 {@code now}），不是 {@code request_payload} 里的原文——
 * 原文保留在 JSON 中，两者不一致时以列为准（W1-2 决议 D5）。</p>
 *
 * <p><b>V31 再加一列 {@code spi_used}（jsonb）</b>：记录本次判定参与的 L2 扩展点
 * （实现类 / 耗时 / 是否降级 / 降级原因）。用 JSON 数组而不是拆列，是因为扩展点参与是
 * "0..4 条、结构相同"的重复事实；拆列等于把四个 SPI 写死进表结构，将来新增扩展点就要改 DDL。
 * 该列<b>只记事实、不记决定</b>，且判定结果不依赖它（ADR-014 / I3）。</p>
 */
@Mapper
public interface AuthzDecisionLogMapper {

    @Insert("""
            INSERT INTO orgauth_authz.authz_decision_log
                (log_id, tenant_id, party_id, request_payload, decision,
                 latency_ms, policy_version, trace_id,
                 created_by, created_at, updated_by, updated_at,
                 client_id, decision_path, as_of, as_known_at, action_code,
                 subject_isolation_unit_id, resource_isolation_unit_id, penetration_grant_id,
                 collection_id, collection_version, filtered_out_count, spi_used,
                 position_id, grant_sources, agent_id, on_behalf_of, delegation_id,
                 approval_ticket_id)
            VALUES
                (#{logId}, #{tenantId}, #{partyId}, #{payload}::jsonb, #{decision},
                 #{latencyMs}, #{policyVersion}, #{traceId},
                 #{actorId}, #{now}, #{actorId}, #{now},
                 #{clientId}, #{decisionPath}, #{asOf}, #{asKnownAt}, #{actionCode},
                 #{subjectIsolationUnitId}, #{resourceIsolationUnitId}, #{penetrationGrantId},
                 #{collectionId}, #{collectionVersion}, #{filteredOutCount}, #{spiUsed}::jsonb,
                 #{positionId}, #{grantSources}::jsonb, #{agentId}, #{onBehalfOf}, #{delegationId},
                 #{approvalTicketId})
            """)
    int insert(@Param("logId") String logId,
               @Param("tenantId") String tenantId,
               @Param("partyId") String partyId,
               @Param("payload") String payloadJson,
               @Param("decision") String decision,
               @Param("latencyMs") int latencyMs,
               @Param("policyVersion") long policyVersion,
               @Param("traceId") String traceId,
               @Param("actorId") String actorId,
               @Param("now") Instant now,
               @Param("clientId") String clientId,
               @Param("decisionPath") String decisionPath,
               @Param("asOf") Instant asOf,
               @Param("asKnownAt") Instant asKnownAt,
               @Param("actionCode") String actionCode,
               @Param("subjectIsolationUnitId") String subjectIsolationUnitId,
               @Param("resourceIsolationUnitId") String resourceIsolationUnitId,
               @Param("penetrationGrantId") String penetrationGrantId,
               // ADR-016 R1 / D3：集合 id、版本、被隔离/视图过滤掉的成员数。
               // 不写成员 id 列表（D8）；多集合时列上承载主集合，完整计数在 payload.collection_scope。
               @Param("collectionId") String collectionId,
               @Param("collectionVersion") Integer collectionVersion,
               @Param("filteredOutCount") Integer filteredOutCount,
               // V31 / ADR-014：本次判定参与的 L2 扩展点清单（JSON 数组：
               // spi / impl / ms / degraded / reason）。未参与任何扩展点时为 NULL。
               // 只记事实、不记决定——spi_used 里永远不出现 decision / allowed 之类字段。
               @Param("spiUsed") String spiUsedJson,
               // ADR-019 / V35：会话任职的岗位与命中来源（可空）。
               @Param("positionId") String positionId,
               @Param("grantSources") String grantSourcesJson,
               // Agent 与委托 / V38：Agent 三列（普通请求为 null）。
               // 注意：这三个 @Param 与上面的 SQL 占位符必须成对出现——漏了不会编译报错，
               // 只会在运行期抛 "There is no getter for property named 'agentId'"
               // （同步写路径才会走到，异步批量写走 DecisionLogBatchWriter，两处都要改）。
               @Param("agentId") String agentId,
               @Param("onBehalfOf") String onBehalfOf,
               @Param("delegationId") String delegationId,
               // 审批闸门 / V40：审批工单（仅 REQUIRE_APPROVAL 非空）。
               @Param("approvalTicketId") String approvalTicketId);

    /**
     * 异步批量落库（ADR-018 §3）：一个 flush 周期只发一条多行 INSERT。
     *
     * <p>与单条 {@link #insert} 的列清单、jsonb 转换、参数顺序必须逐列一致；
     * 改一处就要同步改另一处（有测试断言条数与列值）。批量大小由调用方控制
     * （默认 100 × 24 列，远低于 PG 65535 参数上限）。</p>
     */
    @Insert("""
            <script>
            INSERT INTO orgauth_authz.authz_decision_log
                (log_id, tenant_id, party_id, request_payload, decision,
                 latency_ms, policy_version, trace_id,
                 created_by, created_at, updated_by, updated_at,
                 client_id, decision_path, as_of, as_known_at, action_code,
                 subject_isolation_unit_id, resource_isolation_unit_id, penetration_grant_id,
                 collection_id, collection_version, filtered_out_count, spi_used,
                 position_id, grant_sources, agent_id, on_behalf_of, delegation_id,
                 approval_ticket_id)
            VALUES
                <foreach collection="entries" item="e" separator=",">
                (#{e.logId}, #{e.tenantId}, #{e.partyId}, CAST(#{e.payload} AS jsonb), #{e.decision},
                 #{e.latencyMs}, #{e.policyVersion}, #{e.traceId},
                 #{e.actorId}, #{e.now}, #{e.actorId}, #{e.now},
                 #{e.clientId}, #{e.decisionPath}, #{e.asOf}, #{e.asKnownAt}, #{e.actionCode},
                 #{e.subjectIsolationUnitId}, #{e.resourceIsolationUnitId}, #{e.penetrationGrantId},
                 #{e.collectionId}, #{e.collectionVersion}, #{e.filteredOutCount},
                 CAST(#{e.spiUsed} AS jsonb), #{e.positionId}, CAST(#{e.grantSources} AS jsonb),
                 #{e.agentId}, #{e.onBehalfOf}, #{e.delegationId},
                 #{e.approvalTicketId})
                </foreach>
            </script>
            """)
    int insertBatch(@Param("entries") List<DecisionLogEntry> entries);
}
