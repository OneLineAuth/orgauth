package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;

/**
 * 任职会话与维度解析的数据源（契约 v2.0 §2/§3）。
 *
 * <p><b>只读 {@code orgauth_authz.*}</b>：任职有效性一律取自
 * {@code orgauth_authz.authz_assignment_snapshot}，禁止跨 schema 读
 * {@code orgauth_assign.*}（TD-007 的边界；跨 schema 读会让 authz 的判定随 assign 的
 * 在线写入漂移，也无法按 {@code as_known_at} 回放）。</p>
 *
 * <p><b>为什么单开 mapper 而不是改 {@code AuthzQueryMapper}</b>：任职解析是"身份"问题，
 * 授权事实查询是"权限"问题；两者共用接口会诱使后续在授权 SQL 里顺手 JOIN 任职，
 * 再次把"按人取并集"带回来。既有 mapper 的语义保持不动。</p>
 */
@Mapper
public interface AuthzSessionMapper {

    /**
     * 某人在某时点的<b>有效任职集合</b>（契约 §2-P4）。
     *
     * <p>双轴过滤：{@code valid_from <= as_of < valid_to} 且
     * {@code transaction_from <= as_known_at < transaction_to}。
     * 同一任职可能有多个版本行命中的理论情况（版本窗口本应互斥），用
     * {@code DISTINCT ON} 取最新版本，保证返回的是"任职"而不是"任职版本"，
     * 否则候选数会虚高、把单任职误判成多任职。</p>
     *
     * <p>不按 {@code is_primary} 排序、不 limit 1：多任职时必须让上层拿到全部候选并拒绝，
     * 任何"取主任职"的排序都是契约禁止的回落。</p>
     */
    @Select("""
            SELECT DISTINCT ON (a.assignment_id)
                   a.assignment_id      AS "assignmentId",
                   a.party_id           AS "partyId",
                   a.org_unit_id        AS "orgUnitId",
                   a.legal_entity_id    AS "legalEntityId",
                   a.position_id        AS "positionId",
                   a.is_primary         AS "primary",
                   a.version_no         AS "versionNo",
                   a.valid_from         AS "validFrom",
                   a.valid_to           AS "validTo",
                   a.transaction_from   AS "transactionFrom",
                   a.transaction_to     AS "transactionTo"
            FROM orgauth_authz.authz_assignment_snapshot a
            WHERE a.tenant_id = #{tenantId}
              AND a.party_id = #{partyId}
              AND a.valid_from <= #{asOf}
              AND a.valid_to > #{asOf}
              AND a.transaction_from <= #{asKnownAt}
              AND a.transaction_to > #{asKnownAt}
            ORDER BY a.assignment_id, a.version_no DESC
            """)
    List<AssignmentSnapshotRow> selectValidAssignments(@Param("tenantId") String tenantId,
                                                      @Param("partyId") String partyId,
                                                      @Param("asOf") Instant asOf,
                                                      @Param("asKnownAt") Instant asKnownAt);

    /**
     * 指定任职的全部版本（不按人/时点过滤），用于把 1006 的
     * {@code NOT_FOUND / NOT_OWNED / NOT_ACTIVE} 区分开。
     *
     * <p>为什么不用"查不到就是不存在"：契约 §2-P1 要求 data.resolution 可判定。
     * 若只查"本人 + 有效"，调用方无法知道是 ID 写错、冒用他人任职、还是历史时点不在职——
     * 这三种的处置完全不同（改请求 / 安全告警 / 换时点）。</p>
     */
    @Select("""
            SELECT a.assignment_id      AS "assignmentId",
                   a.party_id           AS "partyId",
                   a.org_unit_id        AS "orgUnitId",
                   a.legal_entity_id    AS "legalEntityId",
                   a.position_id        AS "positionId",
                   a.is_primary         AS "primary",
                   a.version_no         AS "versionNo",
                   a.valid_from         AS "validFrom",
                   a.valid_to           AS "validTo",
                   a.transaction_from   AS "transactionFrom",
                   a.transaction_to     AS "transactionTo"
            FROM orgauth_authz.authz_assignment_snapshot a
            WHERE a.tenant_id = #{tenantId}
              AND a.assignment_id = #{assignmentId}
            ORDER BY a.version_no DESC
            """)
    List<AssignmentSnapshotRow> selectAssignmentHistory(@Param("tenantId") String tenantId,
                                                        @Param("assignmentId") String assignmentId);

    /**
     * 租户的<b>全部</b>维度定义（契约 §3；v2 首版按当前启用集合计数，§10-T1 未关闭）。
     *
     * <p>为什么把停用行也查出来：契约要求"维度停用"与"维度不存在"都回
     * {@code TS-AUTHZ-1008}，但两者是不同运维事实。把 {@code is_active} 交给解析层，
     * 既能在计数时只算启用行（N），又能让停用行在显式指定时明确落 1008，
     * 而不是因为查询条件把它过滤掉、看起来像"编码写错了"。</p>
     *
     * <p>空集合有明确语义：存量租户尚未配置维度（0 维过渡态），由上层按隐式
     * {@code DEFAULT} 处理；不能把"查不到"当成"维度表坏了"而放行，也不能凭空造一个主维度。</p>
     */
    @Select("""
            SELECT dimension_code AS "dimensionCode",
                   view_id        AS "viewId",
                   is_active      AS "active"
            FROM orgauth_authz.scope_dimension
            WHERE tenant_id = #{tenantId}
            ORDER BY dimension_code
            """)
    List<ScopeDimensionRow> selectDimensions(@Param("tenantId") String tenantId);
}
