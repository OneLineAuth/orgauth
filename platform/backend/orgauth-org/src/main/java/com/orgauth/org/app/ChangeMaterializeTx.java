package com.orgauth.org.app;

import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.temporal.WriteActor;
import com.orgauth.common.temporal.WriteActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.domain.LifecycleStatus;
import com.orgauth.org.domain.OrgHierarchy;
import com.orgauth.org.domain.OrgUnit;
import com.orgauth.org.domain.OrgUnitRepository;
import com.orgauth.org.infra.ChangeEventMapper;
import com.orgauth.org.infra.OrgHierarchyMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * 物化的"单变更事务体"。
 *
 * <p><b>为什么是单变更而不是单租户</b>：一个事务里物化多条变更时，
 * 只要其中一条失败（尤其是参与者是 {@code @Transactional} 时），整个事务会被标 rollback-only，
 * 其余本来能成功的工单也会一起回滚。拆成"一条变更一个事务"后，失败只影响自己。</p>
 *
 * <p><b>为什么单独一个 Bean 而不是写在 {@link ChangeMaterializer} 里</b>：
 * RLS 是靠 AOP 切面在 <b>带 @Transactional 的方法</b>上执行 {@code SET LOCAL app.current_tenant} 的。
 * 若把这段逻辑放在调度器的普通方法里（或同一个类的自调用），切面不会生效，
 * 查询就会被 RLS 过滤成 0 行——表现为"扫描得到租户，却一条待物化工单都看不到"。
 * 2026-11-06 实测踩过这个坑：工单明明是 EFFECTIVE 且已到生效日，驱动器却什么都没做。</p>
 */
@Component
public class ChangeMaterializeTx {

    private static final Logger log = LoggerFactory.getLogger(ChangeMaterializeTx.class);
    private static final String SYSTEM_ACTOR = "SYSTEM_MATERIALIZER";

    private final ChangeEventMapper mapper;
    private final OrgUnitRepository orgUnitRepository;
    private final MoveExecutionService moveExecutionService;
    private final ClockProvider clock;
    private final ChangeExecutionLogWriter logWriter;
    private final OrgHierarchyMapper hierarchyMapper;

    public ChangeMaterializeTx(ChangeEventMapper mapper, OrgUnitRepository orgUnitRepository,
                               MoveExecutionService moveExecutionService, ClockProvider clock,
                               ChangeExecutionLogWriter logWriter, OrgHierarchyMapper hierarchyMapper) {
        this.mapper = mapper;
        this.orgUnitRepository = orgUnitRepository;
        this.moveExecutionService = moveExecutionService;
        this.clock = clock;
        this.logWriter = logWriter;
        this.hierarchyMapper = hierarchyMapper;
    }

    /**
     * 物化一张到期工单。
     *
     * <p>事务内会再查一次 {@code selectDueChange}：调度器的到期清单是几秒前的快照，
     * 期间可能已被其他实例物化。以事务内的当前事实为准，避免重复写。</p>
     *
     * @return 1 = 本次真正物化；0 = 已被别人物化 / 不在到期清单
     */
    @Transactional
    public int materializeOne(String tenantId, String changeId) {
        // 事务已经开了，这里补上下文给 RLS 切面用
        TenantContext.set(tenantId);
        try {
            Map<String, Object> change = mapper.selectDueChange(tenantId, changeId);
            if (change == null) {
                return 0;
            }
            try {
                return materialize(tenantId, change) ? 1 : 0;
            } catch (RuntimeException e) {
                logWriter.failed(tenantId, changeId, e);
                throw e;
            }
        } finally {
            TenantContext.clear();
        }
    }

    private boolean materialize(String tenantId, Map<String, Object> change) {
        String changeId = str(change, "changeId");
        String changeType = str(change, "changeType");
        Instant effectiveFrom = LocalDate.parse(str(change, "effectDate"))
                .atStartOfDay(ZoneOffset.UTC).toInstant();

        ActorContext.set(SYSTEM_ACTOR);
        try {
            if ("DISSOLVE".equals(changeType)) {
                closeOut(str(change, "targetOrgUnitId"), effectiveFrom);
            } else if ("MERGE".equals(changeType)) {
                for (Map<String, Object> mapping : mapper.selectOrgMappings(tenantId, changeId)) {
                    closeOut(str(mapping, "sourceId"), effectiveFrom);
                }
            } else if ("MOVE".equals(changeType) || "LEVEL_CHANGE".equals(changeType)) {
                String movedId = str(change, "targetOrgUnitId");
                String newParentId = mapper.selectOrgMappingTarget(tenantId, changeId, movedId);
                if (newParentId == null) {
                    throw new IllegalStateException(
                            "搬迁/层级调整工单缺少 节点→新父 映射，无法物化：" + changeId);
                }
                // 幂等：重复工单的目标状态可能早已满足；此时视为已落库，不抛错。
                java.util.List<OrgHierarchy> currentRows =
                        hierarchyMapper.selectCurrentByChildAllViews(tenantId, movedId);
                String currentParent = currentRows.size() == 1 ? currentRows.get(0).getParentId() : null;
                if (currentRows.size() == 1 && java.util.Objects.equals(currentParent, newParentId)) {
                    log.info("物化跳过：目标状态已满足 change_id={} moved={} parent={}",
                            changeId, movedId, newParentId);
                } else {
                    // 与立即执行共用同一段子树重写；不在这里复制一份逻辑
                    moveExecutionService.move(movedId, newParentId, effectiveFrom, changeId);
                }
            } else {
                log.warn("物化跳过：未支持的变更类型 {}（change_id={}）", changeType, changeId);
                return false;
            }
        } finally {
            ActorContext.clear();
        }

        if (mapper.markMaterialized(tenantId, changeId, SYSTEM_ACTOR, clock.now()) == 0) {
            return false;   // 已被别的实例物化（幂等）
        }
        ActorContext.set(SYSTEM_ACTOR);
        try {
            logWriter.info(tenantId, changeId, "MATERIALIZED", "到期物化完成",
                    Map.of("change_type", changeType));
        } finally {
            ActorContext.clear();
        }
        log.info("已物化变更 change_id={} type={}", changeId, changeType);
        return true;
    }

    private void closeOut(String orgUnitId, Instant effectiveFrom) {
        OrgUnit unit = orgUnitRepository.findCurrent(orgUnitId)
                .orElseThrow(() -> new IllegalStateException("组织不存在或已失效：" + orgUnitId));
        String lifecycle = String.valueOf(unit.getLifecycleStatus());
        if (!"NORMAL".equals(lifecycle)) {
            log.info("组织 {} 当前为 {}，跳过闭合（幂等）", orgUnitId, lifecycle);
            return;
        }
        WriteActorContext.runAs(WriteActor.SYSTEM_JOB,
                () -> orgUnitRepository.closeAndInsert(unit.withLifecycle(LifecycleStatus.DISSOLVED), effectiveFrom));
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v == null ? null : String.valueOf(v);
    }
}
