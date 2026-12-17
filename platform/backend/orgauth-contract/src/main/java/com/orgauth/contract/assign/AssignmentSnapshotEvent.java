package com.orgauth.contract.assign;

import java.util.List;

/**
 * 任职快照事件（TD-007）：assign 在写事务里发到 outbox，authz 消费后写入
 * {@code authz_assignment_snapshot}。
 *
 * <p><b>为什么 rows 是多行</b>：closeAndInsert 会同时改旧行（闭合）和插新行。
 * 只发新行，快照里的旧行永远停在"仍有效"，历史时点判定就会把已撤销的授权当成还在。</p>
 *
 * <p>时间字段用字符串：{@code "infinity"} 是数据库哨兵值，
 * 不能让 Jackson 把 {@code Instant.MAX} 写成一个 PostgreSQL 不接受的巨大年份。</p>
 */
public record AssignmentSnapshotEvent(
        /** 新版本号（close 时为被闭合的版本号），参与 outbox U14 幂等键 */
        int entityVersion,
        List<AssignmentSnapshotRow> rows
) {
}
