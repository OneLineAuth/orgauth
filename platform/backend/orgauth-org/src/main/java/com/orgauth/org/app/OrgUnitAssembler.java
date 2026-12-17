package com.orgauth.org.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.temporal.RecordStatus;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.contract.org.OrgUnitResponse;
import com.orgauth.org.domain.OrgUnit;

import java.time.Instant;
import java.util.Map;

/**
 * 领域实体 → 对外 DTO 的装配。
 *
 * <p>为什么转换放在 app 层：api 不能碰 domain（ArchUnit A7），domain 不能碰 contract（§2 分层表），
 * 两个"不能碰对方"的中间人只能是 app。前端要加展示字段时改这里，不是改 OrgUnit。
 *
 * <p><b>两个最容易漏的语义转换都收在这里：</b>
 * <ol>
 *   <li>{@code 'infinity' → null}：契约的 valid_to 用 null 表达"至今"。
 *       直接序列化 {@code Instant.MAX} 会让前端显示 "+1000000000 年"，某些日期库还会直接抛异常。</li>
 *   <li>{@code is_readonly}：由服务端算（计划态或非热行 = 只读），不能让前端按 record_status 自己推 ——
 *       前端漏判一个分支就是一次越权写。</li>
 * </ol>
 */
final class OrgUnitAssembler {

    private static final TypeReference<Map<String, Object>> EXT_TYPE = new TypeReference<>() {
    };

    private OrgUnitAssembler() {
    }

    static OrgUnitResponse toResponse(OrgUnit entity, ObjectMapper objectMapper) {
        // 计划态（还没生效）与历史认知行（已被闭合）都不允许在前端操作
        boolean readOnly = entity.getRecordStatus() == RecordStatus.PLANNED || !entity.isHot();

        return new OrgUnitResponse(
                entity.getId(),
                entity.getTenantId(),
                entity.getVersionNo(),
                entity.getOrgCode(),
                entity.getOrgName(),
                entity.getOrgNature() == null ? null : entity.getOrgNature().name(),
                entity.getLifecycleStatus() == null ? null : entity.getLifecycleStatus().name(),
                entity.getRecordStatus() == null ? null : entity.getRecordStatus().name(),
                entity.getParentId(),
                null, // depth：TODO 由 org_hierarchy.path 的 nlevel 填充
                entity.getLegalEntityId(),
                null, // legalEntityName：TODO 跨域取 core.legal_entity（走 spi，不 JOIN）
                null, // leaderPartyId：TODO 由 SOLID 汇报线推导（B3 R09）
                null, // leaderName：TODO 同上，走 spi.PartyQueryService
                // headcount：org 不跨 schema 读任职快照，详情页由前端单独调
                // authz 的 GET /api/v1/org-assignments/count 补齐（禁止跨域 JOIN）
                null, // headcount
                entity.getValidFrom(),
                toApiInstant(entity.getValidTo()),
                entity.getTransactionFrom(),
                parseExt(entity.getExt(), objectMapper),
                readOnly);
    }

    /** 'infinity' → null（API 语义："至今"）。 */
    private static Instant toApiInstant(Instant value) {
        return TemporalConstants.isInfinity(value) ? null : value;
    }

    /**
     * JSONB 字符串 → Map。
     *
     * <p>为什么非法 JSON 不抛异常而返回 null：读路径不能因为一条脏 ext 让整个详情 500。
     * 写路径已由 app 层用 ObjectMapper 生成，理论上不会脏；这里是防御历史数据。
     */
    private static Map<String, Object> parseExt(String raw, ObjectMapper objectMapper) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(raw, EXT_TYPE);
        } catch (Exception ex) {
            return null;
        }
    }
}
