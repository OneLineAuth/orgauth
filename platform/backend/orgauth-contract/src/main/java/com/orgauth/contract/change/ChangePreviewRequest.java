package com.orgauth.contract.change;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 影响预览请求 —— 对齐《P0 接口契约 v1.0》§4 的请求体：
 * {@code { change_type, target_org_unit_id, sources[], effect_date, member_plan[] }}。
 *
 * <p>预览是<b>只读、幂等、不落库</b>（契约 §4 尾注）：可以随便刷，只有 POST /org-changes 才落
 * org_change_impact_item。这条约束决定了本接口不允许有 @Transactional 写操作。
 *
 * <p>member_plan 结构在契约里没有冻结（示例是空数组），因此用 List&lt;Map&gt; 承载并标 TODO，
 * 不在这里凭空发明字段 —— 发明出来的字段一旦被前端依赖，就会变成事实契约。
 */
public record ChangePreviewRequest(

        /** SPLIT / MERGE / DISSOLVE / LEVEL_CHANGE / MOVE（RENAME 走普通编辑，不走变更向导） */
        @NotBlank(message = "change_type 不能为空")
        String changeType,

        /** 变更主体部门；MERGE 时是被并入的主目标。 */
        @NotBlank(message = "target_org_unit_id 不能为空")
        String targetOrgUnitId,

        @NotNull(message = "sources 不能为空")
        List<ChangeSourceSpec> sources,

        @NotNull(message = "effect_date 不能为空")
        LocalDate effectDate,

        /** TODO：结构未冻结（契约 §4 示例为空数组），等 B3 §3.1 的逐人方案定稿后再建类型。 */
        List<Map<String, Object>> memberPlan
) {
}
