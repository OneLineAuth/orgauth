package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

/**
 * 配额读写（配额，契约 §5.4）。
 *
 * <p><b>最要紧的一条：{@link #consumeAtomic} 只能引用 {@code quota_bucket.limit_amount}，
 * 绝不许 JOIN {@code quota_policy}。</b>
 * 桶的 limit 是**建桶时快照**（契约 §5.4.5）：调大调小都只影响下一个窗口。
 * 一旦在扣减时 JOIN policy，`remaining` 就会随"当前配置"漂移——
 * 对账时永远说不清"这个月到底该给多少"，而且调大会当场"变出"余额、
 * 调小会当场"扣成负值"，两类事故都发生过。</p>
 *
 * <p>同理，{@link #selectBucket} 只读桶，不读 policy。</p>
 */
@Mapper
public interface QuotaMapper {

    /**
     * 取生效的配额配置：**先精确匹配 principal，再退回默认规则**（`principal IS NULL`）。
     *
     * <p>为什么用两条查询而不是一条 `ORDER BY (principal IS NULL)`：两条各自条件明确，
     * 生成的执行计划稳定，也便于在日志里区分"命中默认规则"。调用方按
     * {@link QuotaRows.Policy#isDefaultRule()} 记录即可。</p>
     */
    @Select("""
            SELECT p.quota_policy_id AS "quotaPolicyId", p.principal AS "principal",
                   p.action_code AS "actionCode", p.tool_name AS "toolName",
                   p.window_kind AS "windowKind", p.limit_amount AS "limitAmount"
            FROM orgauth_authz.quota_policy p
            WHERE p.tenant_id = #{tenantId}
              AND p.principal = #{principal}
              AND p.action_code = #{actionCode}
              AND p.tool_name = #{toolName}
              AND p.window_kind = #{windowKind}
              AND p.is_active
            LIMIT 1
            """)
    QuotaRows.Policy selectPolicyExact(@Param("tenantId") String tenantId,
                                       @Param("principal") String principal,
                                       @Param("actionCode") String actionCode,
                                       @Param("toolName") String toolName,
                                       @Param("windowKind") String windowKind);

    /** 默认规则（`principal IS NULL`）：同一键只有一条（由 `uk_quota_policy_key` 保证）。 */
    @Select("""
            SELECT p.quota_policy_id AS "quotaPolicyId", p.action_code AS "actionCode",
                   p.tool_name AS "toolName", p.window_kind AS "windowKind",
                   p.limit_amount AS "limitAmount"
            FROM orgauth_authz.quota_policy p
            WHERE p.tenant_id = #{tenantId}
              AND p.principal IS NULL
              AND p.action_code = #{actionCode}
              AND p.tool_name = #{toolName}
              AND p.window_kind = #{windowKind}
              AND p.is_active
            LIMIT 1
            """)
    QuotaRows.Policy selectPolicyDefault(@Param("tenantId") String tenantId,
                                         @Param("actionCode") String actionCode,
                                         @Param("toolName") String toolName,
                                         @Param("windowKind") String windowKind);

    /**
     * 建桶：**limit 从 policy 复制一次**（本窗口内不再变）。
     *
     * <p>冲突（并发已建）时什么都不做；调用方随后重试
     * {@link #consumeAtomic} 即可，不需要应用层锁。</p>
     */
    @Insert("""
            INSERT INTO orgauth_authz.quota_bucket
                (tenant_id, principal, action_code, tool_name, window_kind, window_start,
                 used, limit_amount, updated_at)
            VALUES
                (#{tenantId}, #{principal}, #{actionCode}, #{toolName}, #{windowKind},
                 #{windowStart}, 0, #{limitAmount}, now())
            ON CONFLICT (tenant_id, principal, action_code, tool_name, window_kind, window_start)
            DO NOTHING
            """)
    int ensureBucket(@Param("tenantId") String tenantId,
                     @Param("principal") String principal,
                     @Param("actionCode") String actionCode,
                     @Param("toolName") String toolName,
                     @Param("windowKind") String windowKind,
                     @Param("windowStart") Instant windowStart,
                     @Param("limitAmount") long limitAmount);

    /**
     * 原子扣减：**只看桶的 limit_amount**，不做任何 policy 关联。
     *
     * <p>`WHERE used + #{amount} &lt;= limit_amount` 是唯一正确的判据：
     * 写成 `used &lt; limit_amount` 会在 amount &gt; 1 时超卖；
     * 写成 `&lt;` 之外的任何形式（如先查后写）都会在并发下超卖。</p>
     *
     * @return 影响行数；0 表示已达上限（或桶不存在）
     */
    @Update("""
            UPDATE orgauth_authz.quota_bucket
               SET used = used + #{amount}, updated_at = now()
             WHERE tenant_id = #{tenantId}
               AND principal = #{principal}
               AND action_code = #{actionCode}
               AND tool_name = #{toolName}
               AND window_kind = #{windowKind}
               AND window_start = #{windowStart}
               AND used + #{amount} <= limit_amount
            """)
    int consumeAtomic(@Param("tenantId") String tenantId,
                      @Param("principal") String principal,
                      @Param("actionCode") String actionCode,
                      @Param("toolName") String toolName,
                      @Param("windowKind") String windowKind,
                      @Param("windowStart") Instant windowStart,
                      @Param("amount") long amount);

    /** 读桶（`/check` 的 remaining 与 consume 的失败判别都靠它）。**只读桶，不读 policy**。 */
    @Select("""
            SELECT b.used AS "used", b.limit_amount AS "limitAmount"
            FROM orgauth_authz.quota_bucket b
            WHERE b.tenant_id = #{tenantId}
              AND b.principal = #{principal}
              AND b.action_code = #{actionCode}
              AND b.tool_name = #{toolName}
              AND b.window_kind = #{windowKind}
              AND b.window_start = #{windowStart}
            """)
    QuotaRows.Bucket selectBucket(@Param("tenantId") String tenantId,
                                  @Param("principal") String principal,
                                  @Param("actionCode") String actionCode,
                                  @Param("toolName") String toolName,
                                  @Param("windowKind") String windowKind,
                                  @Param("windowStart") Instant windowStart);

    /** 幂等回读：命中即"已扣过"，直接返回**首次**结果（契约 §5.4.6 幂等三条）。 */
    @Select("""
            SELECT c.used_after AS "usedAfter", c.remaining_after AS "remainingAfter",
                   c.window_kind AS "windowKind", c.window_start AS "windowStart"
            FROM orgauth_authz.quota_consume c
            WHERE c.tenant_id = #{tenantId} AND c.request_id = #{requestId}
            """)
    QuotaRows.Consume selectConsume(@Param("tenantId") String tenantId,
                                    @Param("requestId") String requestId);

    /** 写流水；主键冲突说明并发同 request_id，调用方回滚后回读首次结果。 */
    @Insert("""
            INSERT INTO orgauth_authz.quota_consume
                (tenant_id, request_id, principal, action_code, tool_name, window_kind,
                 window_start, amount, used_after, remaining_after, consumed_at)
            VALUES
                (#{r.tenantId}, #{r.requestId}, #{r.principal}, #{r.actionCode}, #{r.toolName},
                 #{r.windowKind}, #{r.windowStart}, #{r.amount}, #{r.usedAfter},
                 #{r.remainingAfter}, now())
            """)
    int insertConsume(@Param("r") QuotaRows.ConsumeRecord record);
}
