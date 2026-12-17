package com.orgauth.spi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 身份上下文：人 + 当前任职（ADR-014 E2）。
 *
 * <p><b>刻意不含 {@code dimension} 字段</b>：维度是内核契约，扩展不得改变。
 * 这条用类型系统强制，而不是靠注释约束——见架构测试 G7_1。</p>
 *
 * <p><b>失败语义</b>：无有效任职 / 任职不唯一且未指定 → 返回 {@link #absent()} 让内核按自己的
 * 解析结果处理；<b>框架</b>在超时或异常时降级为"不可用"，由调用方收紧为拒绝。
 * 绝不允许"多条任职取并集"——并集就是权限放大。</p>
 *
 * @param partyId                  人 id
 * @param assignmentId             本次会话采用的任职 id；null 表示未解析
 * @param legalEntityId            任职所属法人；null 表示未采集（不是"无限制"）
 * @param orgUnitId                任职所属组织
 * @param concurrentAssignmentIds  并发任职 id 列表（只读事实，供审批人等场景判断）；
 *                                 绝不可被解释成"这些任职的授权并集"
 * @param resolvedBy               解析来源（实现标识 / 内核 / 默认），只用于审计
 * @param absent                   true = 本扩展点未参与（默认实现），内核保持既有解析结果
 */
public record SubjectContext(
        String partyId,
        String assignmentId,
        String legalEntityId,
        String orgUnitId,
        List<String> concurrentAssignmentIds,
        String resolvedBy,
        boolean absent
) {

    public SubjectContext {
        List<String> copy = new ArrayList<>();
        if (concurrentAssignmentIds != null) {
            for (String id : concurrentAssignmentIds) {
                if (id != null && !id.isBlank()) {
                    copy.add(id);
                }
            }
        }
        concurrentAssignmentIds = Collections.unmodifiableList(copy);
    }

    /** 未参与（默认实现）：内核沿用自己已解析的任职会话，行为与 v1.2 完全一致。 */
    public static SubjectContext none() {
        return new SubjectContext(null, null, null, null, List.of(), "NO_EXTENSION", true);
    }

    /** 解析出的身份上下文。 */
    public static SubjectContext of(String partyId, String assignmentId, String legalEntityId,
                                    String orgUnitId, List<String> concurrentAssignmentIds,
                                    String resolvedBy) {
        return new SubjectContext(partyId, assignmentId, legalEntityId, orgUnitId,
                concurrentAssignmentIds, resolvedBy, false);
    }
}
