package com.orgauth.contract.authz;

import java.util.Map;

/**
 * 被判定资源 —— 契约 §7 / 架构 §6.1。
 *
 * <p><b>context_attributes 是 Fail-closed 的开关</b>：
 * OrgAuth不反向查业务库（规范 §5 禁止跨库），资源归属组织的属性必须由业务方在请求里给出。
 * 缺了 org_id 之类的关键属性，引擎只能拒绝（TS-AUTHZ-400 CONTEXT_INCOMPLETE），
 * 绝不能"猜一个"或"当成全公司可见"。
 */
public record CheckResource(
        /** 资源类型编码，对应 resource_type.resource_code，如 'order' */
        String type,
        /** 资源实例 ID */
        String id,
        /** 归属属性：必须含 org_id；SELF 策略还需要 owner_party_id。 */
        Map<String, Object> contextAttributes
) {
}
