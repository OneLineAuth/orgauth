package com.orgauth.contract.org;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.Map;

/**
 * 改部门请求 —— 契约 §3：**只允许改 `org_name` / `ext`**。
 *
 * <p><b>裁决记录（2026-11-05）：`legal_entity_id` 已按评审意见从本 DTO 删除</b>，
 * 不是"保留后拒绝"。理由：
 * <ul>
 *   <li>法人归属变更涉及发薪主体，属组织调整，冻结包 §3.1 判为"仅系统可写（仅经变更工单）"；</li>
 *   <li>若保留字段再返回 409，是让用户"填完才被拒"——409 是并发冲突的语义，不能挪用；</li>
 *   <li>字段不存在，前端根本不会渲染输入框，需要改法人时引导到"发起变更"（变更向导）。</li>
 * </ul>
 * 这条是"用类型系统表达业务权限"的典型：删字段比写 if 判断更可靠。
 *
 * <p>`org_code` 同样不提供（永不可变列，改编码等于换实体）。
 *
 * <p>为什么不是全量 PUT 覆盖：客户端会把读到的旧值原样回传，覆盖并发期间别人写入的新值
 * （lost update），表现为"多出一个内容完全相同的新版本行"，排障时极难识别。
 */
public record UpdateOrgUnitRequest(

        @NotBlank(message = "org_name 不能为空")
        @Size(max = 200, message = "org_name 长度不能超过 200")
        String orgName,

        /** JSON 对象；null 表示不改，{} 表示清空。 */
        Map<String, Object> ext
) {
}
