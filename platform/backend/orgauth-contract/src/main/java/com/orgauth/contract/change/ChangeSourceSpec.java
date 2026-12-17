package com.orgauth.contract.change;

/**
 * 变更源：一个被拆/被并/被移动的部门，以及它的人怎么处理。
 *
 * <p>strategy 取值来自 B3 §3.1：ALL_INHERIT / LIST_PICK / RATIO_HINT / MANUAL_LATER。
 * 用 String 而不是枚举，理由同 CreateOrgUnitRequest：策略集可能 add-only 扩展，
 * 枚举化会让"后端支持了新策略"变成前端的 breaking change。
 *
 * <p>target_id 只在 strategy = ALL_INHERIT 时有意义（整体继承到指定目标），
 * 其余策略由 member_plan 逐人指定。
 */
public record ChangeSourceSpec(
        String orgUnitId,
        String strategy,
        String targetId
) {
}
