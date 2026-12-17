package com.orgauth.assign.app;

import com.orgauth.assign.infra.PositionRefRow;
import com.orgauth.assign.infra.PositionReferenceMapper;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

/**
 * 岗位引用守卫（ADR-019 §1 R1 / v1.6 T0）。
 *
 * <p><b>它解决的问题</b>：{@code assignment.position_id} 历史上允许把岗位名称直接写进去
 * （{@code PersonController} 调岗弹窗），列名像外键、实际是自由文本。结果两种：
 * 岗位授权配好了却没人命中（静默失效），或自由文本"碰巧等于"某个 position_id（越权）。
 * 从 v1.6 起，任何写入 {@code position_id} 的路径都必须先过本守卫。</p>
 *
 * <p><b>四条校验</b>：① 雪花 ID 形态；② 存在；③ 同租户（查询显式带 tenant_id）；
 * ④ 启用；⑤ 所属组织与任职组织一致。任一不满足 → 400 并给出明确原因（不吞成 500）。</p>
 *
 * <p><b>边界</b>：只用于写入侧；判定路径不读组织主数据（TD-007 / ADR-019 D6/D8）。</p>
 */
@Service
public class PositionReferenceGuard {

    /** 雪花 ID 转字符串：只允许数字，长度不超过列宽 32。 */
    private static final Pattern SNOWFLAKE_ID = Pattern.compile("^[0-9]{1,32}$");

    private final PositionReferenceMapper mapper;

    public PositionReferenceGuard(PositionReferenceMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 校验并归一化要写入任职的 position_id。
     *
     * @param positionId 允许为空（P3：空 = 无岗位授权来源，零隐式继承）
     * @param orgUnitId  任职组织；岗位所属组织必须与之一致
     * @return 归一化后的 position_id（null 表示空岗位）
     */
    public String validateForAssignment(String tenantId, String orgUnitId, String positionId) {
        String normalized = normalize(positionId);
        if (normalized == null) {
            return null;
        }
        requireSnowflake(normalized);
        PositionRefRow row = mapper.findCurrentById(tenantId, normalized);
        if (row == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位不存在或不属于当前租户：" + normalized + "；请选择启用中的岗位");
        }
        if (!row.isActive()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位已停用：" + normalized + "；请选择启用中的岗位（停用岗位不能任职）");
        }
        if (orgUnitId == null || !orgUnitId.equals(row.getOrgUnitId())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位 " + normalized + " 属于组织 " + row.getOrgUnitId()
                            + "，与任职组织 " + orgUnitId + " 不一致；请选择该组织下的岗位");
        }
        return normalized;
    }

    /**
     * 导入按岗位编码解析 position_id（T3）。
     *
     * <p>编码不存在 / 已停用 / 组织不一致 → 返回 null（置空 + 行级提示，不中止整批、
     * 不自动建岗位）。这是导入与接口的刻意差异：接口是单条操作，应直接 400；
     * 导入是批量迁移，一条脏数据不能拖垮整批（ADR-019 D5）。</p>
     */
    public String resolveByCodeForImport(String tenantId, String orgUnitId, String positionCode) {
        String code = normalize(positionCode);
        if (code == null || orgUnitId == null) {
            return null;
        }
        PositionRefRow row = mapper.findCurrentByCode(tenantId, code);
        if (row == null || !row.isActive() || !orgUnitId.equals(row.getOrgUnitId())) {
            return null;
        }
        return row.getPositionId();
    }

    /** 导入行级提示：说明为什么置空（T3 要求行级结果提示）。 */
    public String explainImportMiss(String tenantId, String orgUnitId, String positionCode) {
        String code = normalize(positionCode);
        if (code == null) {
            return null;
        }
        PositionRefRow row = mapper.findCurrentByCode(tenantId, code);
        if (row == null) {
            return "岗位编码不存在：" + code + "（已置空，不自动建岗位）";
        }
        if (!row.isActive()) {
            return "岗位已停用：" + code + "（已置空）";
        }
        if (orgUnitId == null || !orgUnitId.equals(row.getOrgUnitId())) {
            return "岗位编码 " + code + " 属于组织 " + row.getOrgUnitId()
                    + "，与导入组织 " + orgUnitId + " 不一致（已置空）";
        }
        return null;
    }

    private static void requireSnowflake(String positionId) {
        if (!SNOWFLAKE_ID.matcher(positionId).matches()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "岗位 ID 格式非法：" + positionId + "（必须是雪花 ID 数字串）；请选择岗位而不是填写名称");
        }
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
