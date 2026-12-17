package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.ChangeEventMapper;
import com.orgauth.org.infra.ChangePreviewMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SPLIT 物化的两段式事务体：认领 / 收尾 / 释放。
 *
 * <p><b>为什么拆成三个短事务</b>：中间要调 assign 的人员迁移接口（最长 30s）。
 * 如果把 HTTP 放在事务里，一个租户的物化会长时间持连接/锁；而且跨服务写不受本地事务控制，
 * 必须显式承认 M1/M2 中间态。设计见 {@code SPLIT未来生效物化_设计_v1.0.md}。</p>
 *
 * <p><b>认领用租约而不是布尔标记</b>：进程崩溃后租约 10 分钟自动过期，其他实例可重新认领；
 * 布尔标记会永久卡住。</p>
 */
@Service
public class SplitMaterializationTx {

    private static final Logger log = LoggerFactory.getLogger(SplitMaterializationTx.class);
    private static final String SYSTEM_ACTOR = "SYSTEM_MATERIALIZER";

    private final ChangeEventMapper mapper;
    private final ChangePreviewMapper previewMapper;
    private final IdGenerator idGenerator;
    private final AuditTrail auditTrail;
    private final ClockProvider clock;
    private final ChangeExecutionLogWriter logWriter;

    public SplitMaterializationTx(ChangeEventMapper mapper, ChangePreviewMapper previewMapper,
                                  IdGenerator idGenerator, AuditTrail auditTrail, ClockProvider clock,
                                  ChangeExecutionLogWriter logWriter) {
        this.mapper = mapper;
        this.previewMapper = previewMapper;
        this.idGenerator = idGenerator;
        this.auditTrail = auditTrail;
        this.clock = clock;
        this.logWriter = logWriter;
    }

    /**
     * 认领一张到期 SPLIT 工单，并在同一事务内读出分流方案、校验目标部门。
     *
     * <p>返回 {@code null} 表示"别人已在物化 / 已物化 / 不是 SPLIT"；
     * 返回带 {@code blockedReason} 的 Claim 表示"认领成功但方案不可执行"，租约已释放。</p>
     */
    @Transactional
    public Claim claim(String tenantId, String changeId) {
        TenantContext.set(tenantId);
        try {
            Map<String, Object> change = mapper.selectDueChange(tenantId, changeId);
            if (change == null || !"SPLIT".equals(str(change, "changeType"))) {
                return null;
            }
            Instant now = clock.now();
            if (mapper.claimMaterializing(tenantId, changeId, now) == 0) {
                return null;
            }

            String sourceOrgId = str(change, "targetOrgUnitId");
            String effectDate = str(change, "effectDate");
            if (!isNormal(tenantId, sourceOrgId)) {
                return blocked(tenantId, changeId, now, sourceOrgId, effectDate,
                        "被拆部门已不是 NORMAL：" + sourceOrgId);
            }

            List<Map<String, Object>> plan = mapper.selectMemberPlan(tenantId, changeId);
            Map<String, List<String>> groups = new LinkedHashMap<>();
            for (Map<String, Object> item : plan) {
                String targetId = str(item, "targetOrgUnitId");
                String assignmentId = str(item, "entityId");
                if (targetId == null || targetId.isBlank()
                        || assignmentId == null || assignmentId.isBlank()) {
                    continue;
                }
                groups.computeIfAbsent(targetId, k -> new ArrayList<>()).add(assignmentId);
            }
            if (groups.isEmpty()) {
                return blocked(tenantId, changeId, now, sourceOrgId, effectDate,
                        "没有可执行的人员分流方案（impact_item 为空）");
            }
            for (String targetId : groups.keySet()) {
                Map<String, Object> target = previewMapper.selectOrgUnit(tenantId, targetId);
                if (target == null || !"NORMAL".equals(str(target, "lifecycleStatus"))) {
                    return blocked(tenantId, changeId, now, sourceOrgId, effectDate,
                            "目标部门不存在或已非 NORMAL：" + targetId);
                }
            }
            logWriter.info(tenantId, changeId, "SPLIT_CLAIMED", "SPLIT 物化认领成功",
                    Map.of("target_count", groups.size(),
                            "assignment_count", groups.values().stream().mapToInt(List::size).sum()));
            return new Claim(changeId, sourceOrgId, effectDate, groups, null);
        } finally {
            TenantContext.clear();
        }
    }

    /** 迁人全部成功：写映射 + 标记已物化 + 释放租约 + 审计。 */
    @Transactional
    public void success(String tenantId, Claim claim) {
        TenantContext.set(tenantId);
        ActorContext.set(SYSTEM_ACTOR);
        try {
            Instant now = clock.now();
            String actor = ActorContext.current();
            for (String targetId : claim.groups().keySet()) {
                mapper.insertMappingIfAbsent(idGenerator.nextId(), tenantId, claim.changeId(), "ORG",
                        claim.sourceOrgUnitId(), targetId, actor, now);
            }
            mapper.markMaterialized(tenantId, claim.changeId(), actor, now);
            mapper.clearMaterializing(tenantId, claim.changeId(), now);
            auditTrail.record("ORG_UNIT_SPLIT_MATERIALIZED", "ORG_UNIT", claim.sourceOrgUnitId(),
                    null, null, AuditTrail.diff(
                            "change_id", claim.changeId(),
                            "target_count", claim.groups().size(),
                            "assignment_count", claim.groups().values().stream()
                                    .mapToInt(List::size).sum(),
                            "effect_date", claim.effectDate()));
            logWriter.info(tenantId, claim.changeId(), "MATERIALIZED", "SPLIT 到期物化完成",
                    Map.of("target_count", claim.groups().size(),
                            "assignment_count", claim.groups().values().stream()
                                    .mapToInt(List::size).sum()));
            log.info("SPLIT 物化完成 change_id={} targets={}", claim.changeId(), claim.groups().size());
        } finally {
            ActorContext.clear();
            TenantContext.clear();
        }
    }

    /** 失败：只释放租约，不动 materialized_at；下一轮 sweep 重试。 */
    @Transactional
    public void release(String tenantId, String changeId, String reason) {
        TenantContext.set(tenantId);
        ActorContext.set(SYSTEM_ACTOR);
        try {
            mapper.clearMaterializing(tenantId, changeId, clock.now());
            auditTrail.record("ORG_UNIT_SPLIT_MATERIALIZE_FAILED", "ORG_CHANGE", changeId,
                    null, null, AuditTrail.diff("reason", reason));
            logWriter.warn(tenantId, changeId, "SPLIT_RELEASED", "SPLIT 物化失败，释放租约",
                    Map.of("reason", reason));
            log.warn("SPLIT 物化失败，释放租约 change_id={}：{}", changeId, reason);
        } finally {
            ActorContext.clear();
            TenantContext.clear();
        }
    }

    private Claim blocked(String tenantId, String changeId, Instant now,
                          String sourceOrgId, String effectDate, String reason) {
        mapper.clearMaterializing(tenantId, changeId, now);
        logWriter.warn(tenantId, changeId, "SPLIT_RELEASED", "SPLIT 物化不可执行", Map.of("reason", reason));
        log.warn("SPLIT 物化认领后不可执行 change_id={}：{}", changeId, reason);
        return new Claim(changeId, sourceOrgId, effectDate, Map.of(), reason);
    }

    private boolean isNormal(String tenantId, String orgUnitId) {
        Map<String, Object> unit = previewMapper.selectOrgUnit(tenantId, orgUnitId);
        return unit != null && "NORMAL".equals(str(unit, "lifecycleStatus"));
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v == null ? null : String.valueOf(v);
    }

    /**
     * @param groups        target_org_unit_id → 该目标下要迁移的任职 ID
     * @param blockedReason 非空表示认领成功但方案不可执行（租约已释放）
     */
    public record Claim(String changeId, String sourceOrgUnitId, String effectDate,
                        Map<String, List<String>> groups, String blockedReason) {
        public boolean blocked() {
            return blockedReason != null && !blockedReason.isBlank();
        }
    }
}
