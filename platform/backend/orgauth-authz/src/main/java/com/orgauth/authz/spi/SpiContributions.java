package com.orgauth.authz.spi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一次判定内所有 SPI 贡献的汇总。
 *
 * <p><b>两条必须分清的状态</b>：
 * <ul>
 *   <li>{@code absent=true}：该扩展点<b>未参与</b>（未注册 / 默认实现）→ 内核保持既有行为；</li>
 *   <li>{@code degraded=true}：该扩展点<b>参与了但失败</b>（超时 / 异常 / null / 结果不一致）
 *       → 按收紧值处理，<b>绝不</b>回落成"未参与"。</li>
 * </ul>
 * 把这两者混同，等于让"扩展坏了"静默退化成"没有扩展"——那正是 I4 要禁止的收宽。</p>
 */
public record SpiContributions(
        ScopeContribution scope,
        SubjectContribution subject,
        ApproverContribution approver,
        ConditionContribution condition,
        List<SpiCallAudit> audits
) {

    public SpiContributions {
        scope = scope == null ? ScopeContribution.none() : scope;
        subject = subject == null ? SubjectContribution.none() : subject;
        approver = approver == null ? ApproverContribution.none() : approver;
        condition = condition == null ? ConditionContribution.none() : condition;
        List<SpiCallAudit> copy = new ArrayList<>();
        if (audits != null) {
            for (SpiCallAudit audit : audits) {
                if (audit != null) {
                    copy.add(audit);
                }
            }
        }
        audits = Collections.unmodifiableList(copy);
    }

    /** 全部未参与：内核行为不变（默认实现 / 未注册）。 */
    public static SpiContributions absent() {
        return new SpiContributions(ScopeContribution.none(), SubjectContribution.none(),
                ApproverContribution.none(), ConditionContribution.none(), List.of());
    }

    /**
     * 范围贡献。
     *
     * @param absent   未参与
     * @param degraded 调用失败（超时 / 异常 / null / 结果被判定为不可信）
     * @param empty    空集（收紧）
     * @param setAll   整个租户范围（内核仍叠加自己的隔离与维度约束）
     * @param orgIds   {@code SET_IDS} 时的组织集合；其他形态为空
     */
    public record ScopeContribution(boolean absent, boolean degraded, boolean empty,
                                    boolean setAll, Set<String> orgIds, String reason) {

        public ScopeContribution {
            Set<String> copy = new LinkedHashSet<>();
            if (orgIds != null) {
                for (String id : orgIds) {
                    if (id != null && !id.isBlank()) {
                        copy.add(id);
                    }
                }
            }
            orgIds = Collections.unmodifiableSet(copy);
        }

        public static ScopeContribution none() {
            return new ScopeContribution(true, false, false, false, Set.of(), "NO_EXTENSION");
        }

        public static ScopeContribution degraded(String reason) {
            return new ScopeContribution(false, true, true, false, Set.of(), reason);
        }

        public static ScopeContribution empty(String reason) {
            return new ScopeContribution(false, false, true, false, Set.of(), reason);
        }

        public static ScopeContribution setAll(String reason) {
            return new ScopeContribution(false, false, false, true, Set.of(), reason);
        }

        public static ScopeContribution setIds(Set<String> orgIds, String reason) {
            return new ScopeContribution(false, false, false, false, orgIds, reason);
        }

        /** 是否必须收紧为拒绝（降级或空集）。 */
        public boolean denies() {
            return !absent && (degraded || empty);
        }

        /** 是否给出了显式 id 集合（需要与内核范围取交）。 */
        public boolean narrowsToIds() {
            return !absent && !degraded && !empty && !setAll && !orgIds.isEmpty();
        }
    }

    /**
     * 身份贡献。
     *
     * <p>{@code degraded=true} 表示"扩展参与了但没给出可信身份"→ 调用方必须拒绝，
     * 不得回落内置解析（回落 = 跳过 SPI，I4 禁止）。</p>
     */
    public record SubjectContribution(boolean absent, boolean degraded, String reason) {

        public static SubjectContribution none() {
            return new SubjectContribution(true, false, "NO_EXTENSION");
        }

        public static SubjectContribution degraded(String reason) {
            return new SubjectContribution(false, true, reason);
        }

        public static SubjectContribution confirmed() {
            return new SubjectContribution(false, false, null);
        }

        public boolean denies() {
            return !absent && degraded;
        }
    }

    /**
     * 审批人贡献。
     *
     * <p>降级时空列表——调用方转人工兜底；空列表本身<b>不是</b>拒绝（ADR-014 E3）。</p>
     */
    public record ApproverContribution(boolean absent, boolean degraded,
                                       List<String> candidateAssignmentIds, String reason) {

        public ApproverContribution {
            List<String> copy = new ArrayList<>();
            if (candidateAssignmentIds != null) {
                for (String id : candidateAssignmentIds) {
                    if (id != null && !id.isBlank()) {
                        copy.add(id);
                    }
                }
            }
            candidateAssignmentIds = Collections.unmodifiableList(copy);
        }

        public static ApproverContribution none() {
            return new ApproverContribution(true, false, List.of(), "NO_EXTENSION");
        }

        public static ApproverContribution degraded(String reason) {
            return new ApproverContribution(false, true, List.of(), reason);
        }

        public static ApproverContribution of(List<String> candidates, String reason) {
            return new ApproverContribution(false, false, candidates, reason);
        }
    }

    /**
     * 条件求值贡献。
     *
     * <p>{@code degraded=true} 时 {@code value} 恒为 false（收紧）。</p>
     */
    public record ConditionContribution(boolean absent, boolean degraded, boolean value, String reason) {

        public static ConditionContribution none() {
            return new ConditionContribution(true, false, false, "NO_EXTENSION");
        }

        public static ConditionContribution degraded(String reason) {
            return new ConditionContribution(false, true, false, reason);
        }

        public static ConditionContribution of(boolean value, String reason) {
            return new ConditionContribution(false, false, value, reason);
        }
    }
}
