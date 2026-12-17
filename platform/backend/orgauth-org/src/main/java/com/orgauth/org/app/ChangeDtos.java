package com.orgauth.org.app;

import java.util.List;
import java.util.Map;

/**
 * 变更预览的请求/响应模型（对齐契约 §4 与前端 {@code types/change.ts}）。
 *
 * <p>字段名用 camelCase，由全局 Jackson 的 SNAKE_CASE 策略转成契约里的 snake_case。
 * 保持 Java 侧惯用命名，而不是为了少一层转换把下划线写进 Java 字段。</p>
 */
public final class ChangeDtos {

    private ChangeDtos() {
    }

    /**
     * 预览请求。
     *
     * <p>比契约里的"提交请求"精简：预览只需要"对谁、做什么、哪天生效"，
     * 不需要 member_plan 与勾选结果（那些是提交时才有的）。</p>
     */
    public record PreviewRequest(
            String changeType,
            String targetOrgUnitId,
            List<SourceInput> sources,
            String effectDate,
            /**
             * 复核时排除的工单 ID（执行前复核要把"自己"排除掉，否则会被自己的 R05 拦住）。
             * 正常预览时传 null。
             */
            String excludeChangeId
    ) {
    }

    public record SourceInput(String orgUnitId, String memberDisposition) {
    }

    /** 阻断/警告/提示项。BLOCK 必须给 fixHint，否则 HR 只能干瞪眼。 */
    public record Issue(String code, String level, String message, String fixHint, boolean acknowledged) {
    }

    /** 影响明细行（契约 §4 的 9 个字段）。 */
    public record ImpactItem(
            String itemId,
            String entityType,
            String entityId,
            String displayName,
            String action,
            boolean selected,
            String blockingLevel,
            String reason,
            Map<String, Object> afterState
    ) {
    }

    /** 汇总：六个数。业务方唯一真正在意的是 rolesLost（会失去权限的角色数）。 */
    public record Summary(
            int affectedPeople,
            int rolesLost,
            int reportingPending,
            int orphanPolicies,
            int blockingCount,
            long estimatedMs
    ) {
    }

    /** 五段结构。前端按这五段渲染，缺一段就是契约破坏。 */
    public record PreviewResult(
            List<Issue> blockings,
            List<Issue> warnings,
            List<Issue> infos,
            Summary summary,
            List<ImpactItem> items
    ) {
    }

    /**
     * 提交请求（契约 §5）。
     *
     * <p>前端会多带 {@code items} 与 {@code acknowledged_codes}，这里不声明也能接收
     * （Jackson 默认忽略未知字段）。真正需要的是"对谁、做什么、哪天生效"。</p>
     */
    public record SubmitRequest(
            String changeType,
            String targetOrgUnitId,
            List<SourceInput> sources,
            String effectDate,
            /**
             * 人员分流方案（SPLIT 必需）。每项表示"某人迁到某目标部门"。
             * MERGE 可以为空（全员迁入载体部门，无需逐人指定）。
             */
            List<MemberPlanItem> memberPlan
    ) {
    }

    /** 人员分流方案的一项。 */
    public record MemberPlanItem(String assignmentId, String targetOrgUnitId) {
    }

    /**
     * 提交结果。
     *
     * <p>{@code change_no} 是<b>派生</b>的展示号，不落库 —— 因为 DDL 里
     * {@code org_change_event} 没有 change_no 列。这是笔要还的账（属于已知限制），
     * 正式做法是加一列 + 按租户/年度的序列，否则"单号"无法用于对账与检索。</p>
     */
    public record SubmitResult(String changeId, String changeNo, String status) {
    }

    /** 执行结果。{@code status} 正常为 EFFECTIVE；抛异常时事务回滚，工单会退回 PENDING。 */
    public record ExecuteResult(String changeId, String status, java.time.Instant executedAt) {
    }
}
