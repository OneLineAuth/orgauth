package com.orgauth.contract.org;

/**
 * 组织单元"编码 → 名称"的一行（内部接口 {@code GET /internal/v1/org-units/names} 用）。
 *
 * <p><b>为什么单独一个契约：</b>authz 的集合展开接口只持有组织 ID（快照里没有名称），
 * 要把「OU-GROUP-FUEL」显示成「集团燃料部」就只能向 org 要名称。名称属于 org 的业务主数据，
 * authz 不得跨 schema 直读 {@code orgauth_org.org_unit}，因此走既有内部快照通道（HMAC）
 * 取一份最小投影：只要 id + 当前名称。</p>
 */
public record OrgUnitNameRow(
        String orgUnitId,
        String orgName
) {
}
