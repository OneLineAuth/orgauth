package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;

/**
 * 隔离单元判定的唯一数据源（ADR-015 D3/D4/D5/D8）。
 *
 * <p><b>只读本 schema 快照</b>：{@code authz_org_isolation_snapshot} 是 /check 的唯一来源，
 * 禁止在判定路径上跨 schema 读 {@code orgauth_org}（ADR-013 R10 / TD-007）。
 * 两次点查都走 {@code uk_aaois_current}（tenant_id, org_unit_id），不递归组织树。</p>
 *
 * <p><b>为什么单开 mapper</b>：隔离是"授权之前的硬闸门"，与授权事实查询语义不同；
 * 混进 {@code AuthzQueryMapper} 会诱使后续把闸门条件塞进 grants SQL，
 * 重新变成"先读授权再收窄"（ADR-015 §3 否决的方案）。</p>
 */
@Mapper
public interface IsolationMapper {

    /**
     * 组织节点当前归属的隔离单元（点查）。
     *
     * <p>只认"当前 + ACTIVE"行：{@code transaction_to='infinity'} 命中唯一当前快照，
     * {@code record_status='ACTIVE'} 排除尚未生效的计划行。查不到返回 {@code null}，
     * 由判定层 fail-closed（{@code ISOLATION_UNRESOLVED:}），绝不回落租户。</p>
     */
    @Select("""
            SELECT s.isolation_unit_id AS "isolationUnitId",
                   s.isolation_path::text AS "isolationPath"
            FROM orgauth_authz.authz_org_isolation_snapshot s
            WHERE s.tenant_id = #{tenantId}
              AND s.org_unit_id = #{orgUnitId}
              AND s.transaction_to = 'infinity'::timestamptz
              AND s.record_status = 'ACTIVE'
            LIMIT 1
            """)
    IsolationUnitRow selectCurrentIsolationUnit(@Param("tenantId") String tenantId,
                                                @Param("orgUnitId") String orgUnitId);

    /**
     * 租户当前隔离单元数量（D8：多单元租户不得下发裸 {@code ALL}）。
     *
     * <p><b>P0-1（性能基线 §4.2）</b>：这里是主键点查一行
     * {@code orgauth_authz.isolation_unit_stat}，不再对 1 万行隔离快照做
     * {@code COUNT(DISTINCT)}。统计由 authz 内 {@code authz_org_isolation_snapshot}
     * 同步触发器维护（V29/V30，ADR-013 F1：不跨 schema 写），判定路径只读、
     * 绝不回退到全表 count。</p>
     *
     * <p>查不到时返回 {@code null}，调用侧按 <b>0</b> 处理（收紧口径：不触发回退扫描）。</p>
     */
    @Select("""
            SELECT s.unit_count
            FROM orgauth_authz.isolation_unit_stat s
            WHERE s.tenant_id = #{tenantId}
            """)
    Integer selectTenantIsolationUnitCount(@Param("tenantId") String tenantId);

    /**
     * 查主体对"资源所在单元"的有效穿透授权（ADR-015 D5）。
     *
     * <p>命中条件：显式授权主体（v1.2 只启用 PARTY）+ 目标单元覆盖资源路径
     * （{@code resourcePath <@ target_path}，层级只向下包含）+ 资源类型（NULL 为通配）
     * + 判定时点在有效期内。不在这里校验方向：方向由授权创建时约束
     * "上级→下级"，判定侧只消费 {@code target_path}。</p>
     *
     * <p><b>显式拒绝优先于穿透</b>：本方法在 {@code explicitDenyMapper.match} 之前调用，
     * 但穿透命中只表示"闸门放行"，第 6 步显式拒绝仍会把结果拉回 DENY。</p>
     */
    @Select("""
            SELECT g.grant_id                 AS "grantId",
                   g.from_isolation_unit_id   AS "fromIsolationUnitId",
                   g.target_isolation_unit_id AS "targetIsolationUnitId",
                   g.reason                   AS "reason",
                   g.approved_by              AS "approvedBy"
            FROM orgauth_authz.isolation_penetration_grant g
            WHERE g.tenant_id = #{tenantId}
              AND g.subject_type = 'PARTY'
              AND g.subject_id = #{partyId}
              AND g.is_active
              AND g.valid_from <= #{at}
              AND g.valid_to > #{at}
              AND #{resourcePath}::ltree <@ g.target_path
              AND (g.resource_type IS NULL OR g.resource_type = #{resourceType})
            ORDER BY g.valid_from DESC, g.grant_id
            LIMIT 1
            """)
    PenetrationGrantRow selectPenetrationGrant(@Param("tenantId") String tenantId,
                                               @Param("partyId") String partyId,
                                               @Param("resourcePath") String resourcePath,
                                               @Param("resourceType") String resourceType,
                                               @Param("at") Instant at);
}
