package com.orgauth.sdk;

import java.util.Objects;

/**
 * 判定主体：人 +（可选的）任职会话。契约 v2.0 §1。
 *
 * <p><b>为什么不再只有 partyId</b>：同一个人可能有多条任职，不同任职的授权集合不同。
 * v1 按 {@code party_id} 取授权等价于"多任职并集"，会把 A 任职的权限带到 B 任职上。
 * v2 必须显式落到一条任职；{@code actingAssignmentId} 为空时由中心按双时点解析
 * <b>唯一</b>有效任职（0 条或 ≥2 条一律拒绝，不回落主职）。</p>
 *
 * <p>wire 名：{@code subject.party_id} / {@code subject.acting_assignment_id}。</p>
 */
public record Subject(String partyId, String actingAssignmentId) {

    public Subject {
        Objects.requireNonNull(partyId, "partyId 不能为空");
        if (partyId.isBlank()) {
            throw new IllegalArgumentException("partyId 不能为空白");
        }
        if (actingAssignmentId != null && actingAssignmentId.isBlank()) {
            throw new IllegalArgumentException("actingAssignmentId 给出时不能为空白；不指定请传 null");
        }
    }

    /** 不显式指定任职：由中心解析该时点的唯一有效任职。 */
    public static Subject of(String partyId) {
        return new Subject(partyId, null);
    }

    /** 显式以某个任职会话判定。 */
    public static Subject actingAs(String partyId, String assignmentId) {
        return new Subject(partyId, assignmentId);
    }

    public boolean hasActingAssignment() {
        return actingAssignmentId != null;
    }
}
