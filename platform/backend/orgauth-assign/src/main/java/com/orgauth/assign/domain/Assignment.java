package com.orgauth.assign.domain;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.TemporalEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 实体任职（orgauth_assign.assignment）—— 时态实体。
 *
 * <p><b>为什么 assignment 只连实体域</b>：虚拟域（委员会/专项组）用 {@code org_membership}，
 * 不承载编制与发薪主体。两者混用会让"虚拟组织成员"出现在发薪名单里。</p>
 *
 * <p><b>org_nature 是冗余列</b>（冻结包 N11）：排他约束 X01 的 WHERE 需要它，
 * 但 PG 的 EXCLUDE 不能跨表引用 {@code org_unit.org_nature}，只能冗余。
 * 因此它<b>只能由系统写入</b>，且{@code org_unit} 改性质时必须同事务联动
 * —— 这是 W2 变更引擎的职责，不是本实体能保证的。</p>
 */
public class Assignment extends TemporalEntity {

    private String partyId;
    private String orgUnitId;
    private String positionId;
    /** 冗余自 org_unit，供 X01 排他约束的 WHERE 使用；仅系统可写。 */
    private String orgNature;
    private String legalEntityId;
    private boolean primary;
    private AssignmentType assignmentType;

    /** MyBatis 需要无参构造；业务代码请用 {@link #create}。 */
    public Assignment() {
    }

    public static Assignment create(String id, String partyId, String orgUnitId, String positionId,
                                    String orgNature, String legalEntityId,
                                    boolean primary, AssignmentType assignmentType) {
        Assignment assignment = new Assignment();
        assignment.setId(id);
        assignment.partyId = partyId;
        assignment.orgUnitId = orgUnitId;
        assignment.positionId = positionId;
        assignment.orgNature = orgNature == null ? "EMPLOYMENT" : orgNature;
        assignment.legalEntityId = legalEntityId;
        assignment.primary = primary;
        assignment.assignmentType = assignmentType;
        assignment.assertInvariants();
        return assignment;
    }

    /**
     * 产生"新一版"：只改业务可变列。
     *
     * <p><b>为什么改不了 org_unit_id</b>：它在 orgauth.temporal.tables.assignment 里被列为
     * system-only 列——组织迁移必须走变更工单（B3 §3.1 的"人员随组织迁移"），
     * 业务 API 直接改部门会让排他约束的 org_nature 冗余列与真实组织脱节（N11 协议）。
     * 因此这里刻意不接受 org_unit_id / org_nature 参数。</p>
     *
     * <p>时态字段（valid_from 等）也不在这里设置：由内核 {@code AbstractTemporalRepository}
     * 在写入时统一重塑，避免两个地方定义"新版本长什么样"。</p>
     */
    public Assignment withBusinessChange(String positionId, String legalEntityId,
                                         boolean primary, AssignmentType assignmentType) {
        Assignment copy = new Assignment();
        copy.setId(getId());
        copy.setTenantId(getTenantId());
        copy.setVersionNo(getVersionNo());
        copy.setCreatedBy(getCreatedBy());
        copy.partyId = this.partyId;
        copy.orgUnitId = this.orgUnitId;
        copy.orgNature = this.orgNature;
        copy.positionId = positionId;
        copy.legalEntityId = legalEntityId;
        copy.primary = primary;
        copy.assignmentType = assignmentType;
        copy.assertInvariants();
        return copy;
    }

    /**
     * 领域不变量（纯 Java，可脱离数据库单测）。
     *
     * <p>这里只放"实体自身必须成立"的规则；"同一时段是否已有主任职"需要查库，
     * 由数据库排他约束 X01 兜底（应用层只做可读性前置检查）。</p>
     */
    public void assertInvariants() {
        if (partyId == null || partyId.isBlank()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "party_id 不能为空");
        }
        if (orgUnitId == null || orgUnitId.isBlank()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "org_unit_id 不能为空");
        }
        if (assignmentType == null) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "assignment_type 不能为空");
        }
        // D-6：布尔与类型必须一致（数据库侧有 ck_assignment_primary_consistent 兜底）
        if (primary != assignmentType.isPrimary()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT,
                    "is_primary 与 assignment_type 不一致：is_primary=" + primary
                            + "，type=" + assignmentType + "（SECONDMENT 恒为非主职）");
        }
        // 虚拟域不允许走 assignment：那是 org_membership 的职责
        if ("VIRTUAL".equals(orgNature)) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT,
                    "VIRTUAL 节点不能建立任职，请使用 org_membership");
        }
    }

    /**
     * 列快照：供不可变守卫逐列比对。
     * key 必须与 {@code orgauth.temporal.tables.assignment.*} 配置中的列名完全一致。
     */
    @Override
    public Map<String, Object> columnSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(super.columnSnapshot());
        snapshot.put("assignment_id", getId());
        snapshot.put("party_id", partyId);
        snapshot.put("org_unit_id", orgUnitId);
        snapshot.put("position_id", positionId);
        snapshot.put("org_nature", orgNature);
        snapshot.put("legal_entity_id", legalEntityId);
        snapshot.put("is_primary", primary);
        snapshot.put("assignment_type", assignmentType == null ? null : assignmentType.name());
        return snapshot;
    }

    public String getPartyId() {
        return partyId;
    }

    public void setPartyId(String partyId) {
        this.partyId = partyId;
    }

    public String getOrgUnitId() {
        return orgUnitId;
    }

    public void setOrgUnitId(String orgUnitId) {
        this.orgUnitId = orgUnitId;
    }

    public String getPositionId() {
        return positionId;
    }

    public void setPositionId(String positionId) {
        this.positionId = positionId;
    }

    public String getOrgNature() {
        return orgNature;
    }

    public void setOrgNature(String orgNature) {
        this.orgNature = orgNature;
    }

    public String getLegalEntityId() {
        return legalEntityId;
    }

    public void setLegalEntityId(String legalEntityId) {
        this.legalEntityId = legalEntityId;
    }

    public boolean isPrimary() {
        return primary;
    }

    public void setPrimary(boolean primary) {
        this.primary = primary;
    }

    public AssignmentType getAssignmentType() {
        return assignmentType;
    }

    public void setAssignmentType(AssignmentType assignmentType) {
        this.assignmentType = assignmentType;
    }
}
