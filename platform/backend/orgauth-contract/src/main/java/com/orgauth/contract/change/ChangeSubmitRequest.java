package com.orgauth.contract.change;

import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;
import java.util.List;

/**
 * 提交变更请求（POST /api/v1/org-changes）—— 契约 §5：
 * 提交 = 落影响清单 + DRAFT → PENDING；执行是另一个接口（{@code /{id}/execute}），不要合并。
 *
 * <p>请求体契约里未逐字段冻结，这里按"预览参数 + 被勾选的行 + 已确认的 WARN"组合，
 * 全部复用预览的类型，避免两套结构漂移。
 *
 * <p>change_id 可选：前端把预览返回的 change_id 带回来，后端据此校验"预览是否已过期"。
 * 这是**建议**，不是强制 —— 没有它就必须在提交时重算一遍预览（慢但安全）；
 * 有它则可以用预览指纹快速判重，但绝不能因此跳过提交时的规则校验（预览期间数据可能已变）。
 */
public record ChangeSubmitRequest(

        String changeId,

        @NotNull(message = "change_type 不能为空")
        String changeType,

        String targetOrgUnitId,

        List<ChangeSourceSpec> sources,

        @NotNull(message = "effect_date 不能为空")
        LocalDate effectDate,

        /** 只提交被勾选的行；未勾选 = 不处理（BLOCK 行不允许被勾选）。 */
        List<ChangeImpactItem> items,

        /** 已勾选"我已知悉"的 WARN 规则编号（R01-R16）。 */
        List<String> acknowledgedRuleIds,

        /** 变更说明，落 org_change_event.description。 */
        String description
) {
}
