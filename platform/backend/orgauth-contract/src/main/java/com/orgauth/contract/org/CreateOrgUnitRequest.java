package com.orgauth.contract.org;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.Map;

/**
 * 建部门请求 —— 逐字段对齐《P0 接口契约 v1.0》§3：
 * {@code { org_code, org_name, org_nature, parent_id, view_code, legal_entity_id?, effect_date?, ext? }}。
 *
 * <p><b>没有 tenant_id</b>（契约 §0.2）：租户从 token 解析，请求体里出现 tenant_id 视为越权参数。
 *
 * <p><b>没有 transaction_from / record_status / version_no</b>（规范 §8.1）：
 * 客户端只能决定"业务上什么时候生效"（effect_date），不能决定"系统什么时候知道"（tx 轴）。
 *
 * <p><b>effect_date 是 LocalDate 而不是 Instant</b>：契约 §4 的示例是 '2026-12-01'，
 * 业务生效日与系统时间轴必须分离（冻结包 N16 的 effect_date 也是 DATE）。
 * 转成时态轴 Instant 由 app 层按 UTC 当日零点完成。
 *
 * <p>org_nature / view_code 用 String + Pattern 而非枚举：枚举新增取值会直接变成 OpenAPI breaking change，
 * 而冻结包的枚举字典允许 add-only 扩展。
 */
public record CreateOrgUnitRequest(

        @NotBlank(message = "org_code 不能为空")
        @Size(max = 64, message = "org_code 长度不能超过 64")
        String orgCode,

        @NotBlank(message = "org_name 不能为空")
        @Size(max = 200, message = "org_name 长度不能超过 200")
        String orgName,

        /** EMPLOYMENT / VIRTUAL / HYBRID */
        @NotBlank(message = "org_nature 不能为空")
        @Pattern(regexp = "EMPLOYMENT|VIRTUAL|HYBRID", message = "org_nature 只能是 EMPLOYMENT/VIRTUAL/HYBRID")
        String orgNature,

        /** 父节点；空表示根。落到 org_hierarchy（org_unit 表本身没有 parent_id 列）。 */
        @Size(max = 32)
        String parentId,

        /**
         * 组织视图编码；不写死 ADMIN/FUNCTIONAL/VIRTUAL，租户可配置任意合法编码（如 PROJECT）。
         * 必须与 org_view_definition.view_code 对齐：大写字母开头，仅含 A-Z、0-9、下划线，长度 1–32。
         */
        @NotBlank(message = "要求：必填，例如 PROJECT")
        @Size(max = 32, message = "要求：长度 1–32")
        @Pattern(regexp = "^[A-Z][A-Z0-9_]*$",
                message = "要求：大写字母开头，仅含 A-Z、0-9、下划线，长度 1–32。")
        String viewCode,

        @Size(max = 32)
        String legalEntityId,

        /** 业务生效日（YYYY-MM-DD）；空表示立即生效。 */
        LocalDate effectDate,

        /** 自定义字段（JSON 对象）；写入 org_unit.ext(jsonb)。 */
        Map<String, Object> ext
) {
}
