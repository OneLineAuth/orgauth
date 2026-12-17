package com.orgauth.spi;

import java.math.BigDecimal;

/**
 * 业务单据引用（{@link ApproverResolver} 的输入，ADR-014 E3）。
 *
 * <p>只读定位信息，不含单据内容：OrgAuth不反查业务数据（契约 §6.1）。</p>
 */
public record ResourceRef(
        String type,
        String id,
        String orgUnitId,
        String legalEntityId,
        BigDecimal amount
) {
}
