package com.orgauth.org.app;

import java.time.Instant;
import java.util.List;

/**
 * 「无岗位在岗任职」清单（ADR-019 / v1.6 验收 #14，只读）。
 *
 * <p><b>为什么需要它</b>：{@code position_id} 为空 = 该任职没有岗位授权来源，
 * 零继承、不猜同名文本。这类人不会因为「岗位配了角色」而获得任何权限，
 * 但页面上看起来「在岗」，很容易被误判成「岗位授权没生效」。清单把这类人
 * 一次列全，让实施/运维知道有多少人处在这个状态。</p>
 *
 * <p>{@code total} 是全量计数，{@code items} 按组织名 + 工号排序；当前规模
 * （演示库个位数、测试库百余条）不做分页，避免前端为一张核对清单再实现一套翻页。
 * 只读接口，不写审计、不改判定。</p>
 */
public record PositionUnassignedAssignmentsView(long total,
                                                List<UnassignedAssignment> items) {

    /**
     * @param assignmentId 任职 ID
     * @param partyId      人员 ID
     * @param partyName    姓名（core.party，ADR-013 R1 共享平台读）
     * @param orgUnitId    任职组织 ID
     * @param orgUnitName  任职组织名称（org 域自有主数据）
     * @param validFrom    任职业务生效时间
     */
    public record UnassignedAssignment(String assignmentId, String partyId, String partyName,
                                       String orgUnitId, String orgUnitName, Instant validFrom) {
    }
}
