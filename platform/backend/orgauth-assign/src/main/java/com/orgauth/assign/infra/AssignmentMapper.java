package com.orgauth.assign.infra;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.common.temporal.TemporalQuery;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.Instant;

/**
 * assignment 的时态 SQL 接口（实现见 {@code mapper/AssignmentMapper.xml}）。
 *
 * <p>为什么用 XML 而不是注解：三场景查询需要 {@code <choose>} 分支，
 * 注解里拼字符串会让"闭开区间"这种细节散落在 Java 字符串里，改错一个 {@code >=} 就是
 * "一天出现两条当前行"的事故。SQL 集中在一个文件里，评审和 grep 都更容易。</p>
 */
@Mapper
public interface AssignmentMapper {

    /** 按时间轴查询一行（三场景由 XML 的 choose 决定）。 */
    Assignment selectOne(@Param("tenantId") String tenantId,
                         @Param("assignmentId") String assignmentId,
                         @Param("query") TemporalQuery query);

    /** 按 (assignment_id, version_no) 取指定版本（含已闭合）。TD-007 快照事件用。 */
    Assignment selectVersion(@Param("tenantId") String tenantId,
                             @Param("assignmentId") String assignmentId,
                             @Param("versionNo") int versionNo);

    /** 全量快照回填：按 assignment_id/version_no 稳定排序分页。 */
    java.util.List<Assignment> selectSnapshotPage(@Param("tenantId") String tenantId,
                                                  @Param("offset") int offset,
                                                  @Param("limit") int limit);

    long countAll(@Param("tenantId") String tenantId);

    /** 插入一个新版本行。 */
    int insertVersion(Assignment row);

    /** CAS 闭合当前热行：必须带 version_no 与 transaction_to = 'infinity' 两个条件。 */
    int casCloseCurrent(@Param("tenantId") String tenantId,
                        @Param("assignmentId") String assignmentId,
                        @Param("expectedVersionNo") int expectedVersionNo,
                        @Param("closingValidTo") Instant closingValidTo,
                        @Param("transactionNow") Instant transactionNow,
                        @Param("actorId") String actorId);

    /** 该人在给定时点是否已有主任职（应用层可读性前置检查；最终裁判仍是 X01 排他约束）。 */
    int countActivePrimary(@Param("tenantId") String tenantId,
                           @Param("partyId") String partyId,
                           @Param("at") Instant at);
}
