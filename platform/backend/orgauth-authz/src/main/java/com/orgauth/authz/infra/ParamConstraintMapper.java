package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;

/**
 * 参数约束查询（参数约束，契约 §5.1）。
 *
 * <p><b>按 {@code policy_id} 批量取</b>：约束挂在 {@code scope_policy} 上，而"本次判定读到了
 * 哪些策略"已经由授权查询给出（{@code AuthzGrantRow.policyId}）。一条 IN 查询最多一次往返，
 * 不需要 JOIN 进主授权查询（JOIN 会把授权行放大成笛卡尔积）。</p>
 *
 * <p><b>双时态与主授权查询同口径</b>：{@code valid_*} 对 {@code as_of}，
 * {@code transaction_*} 对 {@code as_known_at}。少一条就会用今天的约束判历史请求。</p>
 *
 * <p><b>SQL 里不按合法 op / 合法形态过滤</b>：非法值必须由判定侧转成"不可满足"（fail-closed），
 * 而不是在这里被静默丢弃——丢掉一条约束等于放松限制，方向正好相反。</p>
 */
@Mapper
public interface ParamConstraintMapper {

    @Select("""
            <script>
            SELECT c.constraint_id   AS "constraintId",
                   c.policy_id       AS "policyId",
                   c.param_name      AS "paramName",
                   c.op              AS "op",
                   c.value_json::text AS "valueJson"
            FROM orgauth_authz.param_constraint c
            WHERE c.tenant_id = #{tenantId}
              AND c.valid_from &lt;= #{asOf}
              AND c.valid_to    &gt; #{asOf}
              AND c.transaction_from &lt;= #{asKnownAt}
              AND c.transaction_to    &gt; #{asKnownAt}
              AND c.policy_id IN
              <foreach collection="policyIds" item="pid" open="(" separator="," close=")">#{pid}</foreach>
            ORDER BY c.param_name, c.constraint_id
            </script>
            """)
    List<ParamConstraintRow> selectApplicable(@Param("tenantId") String tenantId,
                                              @Param("policyIds") List<String> policyIds,
                                              @Param("asOf") Instant asOf,
                                              @Param("asKnownAt") Instant asKnownAt);
}
