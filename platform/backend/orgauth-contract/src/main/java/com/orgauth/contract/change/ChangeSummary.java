package com.orgauth.contract.change;

/**
 * 预览汇总数字 —— 契约 §4 冻结的 6 个数字（顶部大卡片）。
 *
 * <p>字段名严格用契约里的：affected_people / roles_lost / reporting_pending /
 * orphan_policies / blocking_count / estimated_ms（Java 侧驼峰，JSON 由全局 SNAKE_CASE 输出）。
 *
 * <p>⚠ 已知冲突：前端 types/change.ts 里叫 affected_person_count / roles_lost_count /
 * reporting_pending_count / scope_invalidated_count / estimated_duration_ms。
 * 契约是冻结件，前端类型是提案，因此以后端契约名为准，前端需同步改名（已列入待裁决）。
 *
 * <p>为什么 estimated_ms 放在 summary 而不是独立的 execution_plan：
 * 契约 §4 只有五段结构，没有 execution_plan 段。B3 §4.1⑤ 的执行计划属于 PENDING，
 * 等契约升级再加，避免后端先造一个前端不认识的段。
 */
public record ChangeSummary(
        long affectedPeople,
        long rolesLost,
        long reportingPending,
        long orphanPolicies,
        int blockingCount,
        long estimatedMs
) {
}
