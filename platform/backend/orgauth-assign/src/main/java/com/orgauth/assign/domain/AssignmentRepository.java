package com.orgauth.assign.domain;

import com.orgauth.common.temporal.TemporalRepository;

import java.util.Optional;

/**
 * 任职仓储接口。
 *
 * <p>与 {@code OrgUnitRepository} 同构：只声明"这是一个时态仓储"，
 * 不新增任何 update/delete —— 时态写入只有 {@code insert / closeAndInsert / close} 三种语义。</p>
 */
public interface AssignmentRepository extends TemporalRepository<Assignment> {

    /**
     * 按主键 (assignment_id, version_no) 取指定版本（含已闭合版本）。
     *
     * <p>TD-007 快照事件需要"旧行闭合后的样子"：closeAndInsert 在仓储内部加载并闭合当前行，
     * 调用方手里的对象不会被改写，因此写事件前必须按版本号回读一次。</p>
     */
    Optional<Assignment> findVersion(String assignmentId, int versionNo);
}
