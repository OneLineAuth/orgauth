package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;

/**
 * 字段级访问规则的持久化入口（V33）。
 *
 * <p><b>只读判定</b>：/check 只用 {@link #selectApplicableRules} 取"本次判定实际命中的
 * 角色/权限"上的规则；规则的增删改由管理端负责，不在判定路径上。</p>
 *
 * <p><b>为什么按 roleIds + permissionIds 批量取，而不是 JOIN 进主授权查询</b>：
 * 一条角色可能有 N 条字段规则，JOIN 会把授权行放大成笛卡尔积，既浪费又会让
 * {@code row_filters} 合成看到重复行；单独一条 IN 查询最多 1 次点查批次。</p>
 *
 * <p><b>为什么 roleIds/permissionIds 都可能为空</b>：GLOBAL 角色没有范围策略、
 * 某些授权只挂权限不挂角色（或反之），调用方负责在两边都为空时不调用本方法；
 * 这里仍用动态 SQL 容纳单边为空，避免 {@code IN ()} 语法错误。</p>
 */
@Mapper
public interface FieldAccessRuleMapper {

    /**
     * 取当前判定时点有效、且授权对象命中的字段规则。
     *
     * <p>两条时间轴与主授权查询一致：{@code valid_*} 用业务时点 {@code asOf}，
     * {@code transaction_*} 用认知时点 {@code asKnownAt}。少一条就会用今天的字段口径
     * 判历史请求。</p>
     *
     * @param roleIds       本次判定实际命中的角色 ID（可为空列表，不可为 null）
     * @param permissionIds 本次判定实际命中的权限 ID（可为空列表，不可为 null）
     * @return 命中的规则行；无命中返回空列表（调用方按"未声明 = HIDDEN"处理）
     */
    List<FieldAccessRuleRow> selectApplicableRules(
            @Param("tenantId") String tenantId,
            @Param("resourceType") String resourceType,
            @Param("roleIds") List<String> roleIds,
            @Param("permissionIds") List<String> permissionIds,
            @Param("asOf") Instant asOf,
            @Param("asKnownAt") Instant asKnownAt);
}
