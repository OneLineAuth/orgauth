package com.orgauth.org.infra;

import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.org.domain.OrgUnit;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;

/**
 * org_unit 的 MyBatis Mapper：只放"一条 SQL 干一件事"的方法，不含任何业务判断。
 *
 * <p><b>为什么没有 updateById / deleteById：</b>
 * 规范 §6 明确不用 MyBatis-Plus 的自动 CRUD，因为它的 updateById 会诱导原地改业务字段。
 * 本 Mapper 唯一允许的 UPDATE 是 {@link #casCloseCurrent}，它只碰闭合列
 * （valid_to / transaction_to / record_status / updated_*），且有 CAS 条件。
 * 这条约束由 {@code orgauth-org} 的 XML 一致性测试守护，而不是靠自觉。
 *
 * <p><b>为什么查询只有一个 selectOne 而不是三个方法：</b>
 * 三场景（当前态 / as_of / as_of + as_known_at）的差异只是谓词，
 * 用一个方法 + {@link TemporalQuery} 分支，可以让"三种查询共用同一个 resultMap、
 * 同一份租户条件"，避免三份 SQL 各自漂移（例如某一份忘了 transaction_to 条件）。
 */
public interface OrgUnitMapper {

    /**
     * 按双时态窗口取一行。
     *
     * <p>这是全表唯一的读入口：谓词分支在 XML 里，与
     * {@link com.orgauth.common.temporal.TemporalSqlBuilder} 的三条规范一一对应。
     */
    OrgUnit selectOne(@Param("tenantId") String tenantId,
                      @Param("orgUnitId") String orgUnitId,
                      @Param("query") TemporalQuery query);

    /** 插入一个版本行（新建 version_no=1，或 closeAndInsert 产生的新版本）。 */
    int insertVersion(OrgUnit row);

    /**
     * CAS 闭合当前热行。
     *
     * <p>三个条件缺一不可：
     * tenant_id（防跨租户写）、org_unit_id + version_no（定位唯一行）、
     * transaction_to = 'infinity'（只允许闭合一次）。
     * 返回 0 表示已被别人闭合 → 上层翻译成 409。
     */
    int casCloseCurrent(@Param("tenantId") String tenantId,
                        @Param("orgUnitId") String orgUnitId,
                        @Param("expectedVersionNo") int expectedVersionNo,
                        @Param("closingValidTo") Instant closingValidTo,
                        @Param("transactionNow") Instant transactionNow,
                        @Param("actorId") String actorId);

    /** 编码占用检查：包含已撤销历史行（U01 要求永不复用）。 */
    int countByCode(@Param("tenantId") String tenantId, @Param("orgCode") String orgCode);

    /**
     * 按编码取当前热行。
     *
     * <p>与 {@link #countByCode} 的分工：count 看全历史（判"这个编码还能不能用"），
     * 本方法只看热行（判"这个编码现在属于谁"，用于 409 回带 existing_org_name）。
     * 编码只被撤销行占用时返回 null —— 那是合法状态，调用方必须容忍。
     */
    OrgUnit selectCurrentByCode(@Param("tenantId") String tenantId,
                                @Param("orgCode") String orgCode,
                                @Param("query") TemporalQuery query);

    /**
     * 该编码历史上最后一版的名称（含已撤销行）。
     *
     * <p>为什么按 version_no 倒序而不是按 valid_from：编码永不可变，版本号才是"认知先后"的稳定序；
     * valid_from 可能被计划态写成一个未来时间，倒序反而不对。
     */
    String selectLatestNameByCode(@Param("tenantId") String tenantId,
                                  @Param("orgCode") String orgCode);

    /** 直接下级（当前态）。 */
    List<OrgUnit> selectByParent(@Param("tenantId") String tenantId,
                                 @Param("parentId") String parentId,
                                 @Param("query") TemporalQuery query);

    /**
     * 批量取当前态名称（id → name），供内部接口给 authz 的集合展开补名称。
     *
     * <p>只投影两列，只取当前热行；id 列表为空时不查库（调用方负责短路）。
     * 这是"名称查询路径"的唯一入口：authz 不得跨 schema 直读 {@code org_unit}。</p>
     */
    java.util.List<java.util.Map<String, Object>> selectCurrentNames(
            @Param("tenantId") String tenantId,
            @Param("orgUnitIds") List<String> orgUnitIds);
}
