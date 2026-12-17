package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 运维指标只读查询（{@code GET /api/v1/insights/metrics}）。
 *
 * <p><b>范围</b>：只读 {@code orgauth_authz} 自己的表，绝不出现 {@code orgauth_org.*}。
 * {@code org_change_event} 在 org schema，本模块被规范 §5 禁止跨域读，因此
 * “超期未物化变更”由接口标为不可用，而不是偷偷 join 过去——跨域 SQL 在拆服务当天就会作废。</p>
 *
 * <p><b>口径来源</b>：{@code platform/ops/metrics.sql} 的 1A/2A/3A/5A。关键三条：</p>
 * <ol>
 *   <li>窗口按 {@code created_at >= from} 裁剪（时间由 app 层传入，便于单测固定时钟）；
 *       分区表按 created_at 分区，窗口过滤同时完成分区裁剪。</li>
 *   <li>{@code client_id IS DISTINCT FROM 'SANDBOX'} 而不是 {@code <>}：
 *       {@code <>} 会把 {@code client_id IS NULL} 的历史行按三值逻辑整行丢掉，
 *       而 NULL（未登记调用方）必须保留并单列。</li>
 *   <li>所有查询都带 {@code tenant_id}；RLS 是第二道防线，不能让“靠 RLS 兜底”成为
 *       跨租户统计的借口。</li>
 * </ol>
 */
@Mapper
public interface OpsMetricsMapper {

    /**
     * 判定量分桶：按调用方 × 决策 × 判定路径聚合。
     *
     * <p>为什么不在 SQL 里直接出 count/deny_count 四个标量：分桶结果的行数是
     * “调用方个数 × 2 × 3”，仍然很小，但让 app 层能独立断言“SANDBOX 被排除”
     * 与“NULL 调用方单列”——这两个口径一旦错了不会报错，只会让报表偏小。</p>
     */
    @Select("""
            SELECT client_id,
                   decision,
                   decision_path,
                   count(*) AS decision_cnt
            FROM orgauth_authz.authz_decision_log
            WHERE tenant_id = #{tenantId}
              AND created_at >= #{from}
              AND client_id IS DISTINCT FROM 'SANDBOX'
            GROUP BY client_id, decision, decision_path
            """)
    List<Map<String, Object>> decisionBuckets(@Param("tenantId") String tenantId,
                                              @Param("from") Instant from);

    /**
     * 延迟直方图：{@code latency_ms} 是整数毫秒，按值聚合后不同值通常只有几十到几百个。
     *
     * <p><b>为什么不是把 {@code percentile_cont(0.95)} 直接写在 SQL 里</b>：
     * 本接口没有可用的数据库单测环境，而 P95 是这个接口最容易被“看起来差不多”骗过去的数字。
     * 按值聚合后，app 层用与 PostgreSQL {@code percentile_cont} 完全一致的线性插值定义计算，
     * 既保持了与 metrics.sql 2A 相同的口径，又能用 10 条已知延迟在单测里钉死结果；
     * 同时避免把 7 天窗口内的全部判定行拉回 JVM（直方图行数与样本量无关）。</p>
     */
    @Select("""
            SELECT latency_ms,
                   count(*) AS sample_count
            FROM orgauth_authz.authz_decision_log
            WHERE tenant_id = #{tenantId}
              AND created_at >= #{from}
              AND client_id IS DISTINCT FROM 'SANDBOX'
            GROUP BY latency_ms
            ORDER BY latency_ms
            """)
    List<Map<String, Object>> latencyHistogram(@Param("tenantId") String tenantId,
                                               @Param("from") Instant from);

    /**
     * 孤儿策略数：指向“已撤销/不存在组织”的 ORG_TREE 范围策略。
     *
     * <p>与 {@link PermissionHealthMapper#orphanedPolicies(String)} 同一套检测逻辑：
     * 以 authz 本地快照 {@code authz_org_path_snapshot} 的当前认知行为准
     * （TD-007 切读后不再 JOIN {@code orgauth_org.org_unit}），本查询只把明细换成计数。
     * 这里额外按 policy_id 去重：同一策略可能挂到多个角色，明细会重复，计数不应重复。</p>
     */
    @Select("""
            SELECT count(DISTINCT sp.policy_id) AS orphan_policies
            FROM orgauth_authz.role_scope_policy rsp
            JOIN orgauth_authz.role r
              ON r.role_id = rsp.role_id AND r.tenant_id = rsp.tenant_id AND r.is_active
            JOIN orgauth_authz.scope_policy sp
              ON sp.policy_id = rsp.policy_id AND sp.tenant_id = rsp.tenant_id AND sp.is_active
            WHERE rsp.tenant_id = #{tenantId}
              AND rsp.transaction_to = 'infinity'::timestamptz
              AND rsp.valid_to = 'infinity'::timestamptz
              AND rsp.record_status = 'ACTIVE'
              AND sp.scope_rule_type = 'ORG_TREE'
              AND NOT EXISTS (
                SELECT 1 FROM orgauth_authz.authz_org_path_snapshot h
                WHERE h.tenant_id = sp.tenant_id
                  AND h.child_id = sp.scope_rule_value ->> 'org_unit_id'
                  AND h.transaction_to = 'infinity'::timestamptz
                  AND h.valid_to = 'infinity'::timestamptz
              )
            """)
    long orphanPolicyCount(@Param("tenantId") String tenantId);
}
