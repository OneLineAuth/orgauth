package com.orgauth.org.domain;

/**
 * 组织性质（冻结包 §4 枚举字典）。
 *
 * <p>VIRTUAL 是"虚拟域节点"（如项目组、委员会）：它参与权限范围计算，但不进入法定汇报链。
 * 这条区分是硬约束 7（视图合法性校验）的基础：行政视图只能挂 EMPLOYMENT，
 * 虚拟视图只能挂 VIRTUAL —— 校验落在服务层，DDL 只保证 VIRTUAL 节点的 legal_entity_id 为空。
 */
public enum OrgUnitNature {

    /** 实体组织：有法人主体、进入法定汇报链。 */
    EMPLOYMENT,

    /** 虚拟组织：无法人主体，只用于范围/角色承载。 */
    VIRTUAL,

    /** 混合：既有实体属性又承担虚拟职能（评审后保留，慎用）。 */
    HYBRID;

    public boolean isVirtualOnly() {
        return this == VIRTUAL;
    }

    /** VIRTUAL 节点必须没有法人主体（冻结包 N11 配套协议）。 */
    public boolean requiresLegalEntity() {
        return this != VIRTUAL;
    }
}
