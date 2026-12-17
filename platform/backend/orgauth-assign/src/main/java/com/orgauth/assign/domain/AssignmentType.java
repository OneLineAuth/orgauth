package com.orgauth.assign.domain;

/**
 * 任职类型（冻结包 §4）。
 *
 * <p>与 {@code is_primary} 的关系由 D-6 裁决定死：
 * {@code is_primary = (assignment_type = 'PRIMARY')}，即 <b>SECONDMENT（借调）恒为非主职</b>。
 * 借调不改变主职归属——否则借调期间会出现"一人两段主职"，直接撞 X01 排他约束。</p>
 */
public enum AssignmentType {

    /** 主任职：一人在同一时段最多一段（GiST 排他约束 X01 兜底）。 */
    PRIMARY,

    /** 兼任：可以有任意多段。 */
    CONCURRENT,

    /** 借调：恒非主职，人员仍归属原部门。 */
    SECONDMENT;

    public boolean isPrimary() {
        return this == PRIMARY;
    }
}
