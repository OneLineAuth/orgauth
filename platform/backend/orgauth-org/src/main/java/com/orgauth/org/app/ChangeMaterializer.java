package com.orgauth.org.app;

import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.ChangeEventMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 变更物化调度器：只负责"遍历租户 + 逐变更调事务体"。
 *
 * <p><b>为什么拆成多个 Bean</b>：RLS 依赖 AOP 切面，切面只对带 {@code @Transactional} 的方法生效。
 * 调度器本身不该开事务——它要跨多个租户；而且一个租户/一个工单失败不能回滚另一个。
 * 所以：<b>调度器管边界，事务体管单条变更</b>。</p>
 *
 * <p>SPLIT 走 {@link SplitMaterializationOrchestrator}（两段式：短事务认领 → 事务外迁人 → 短事务收尾）；
 * 其余类型走 {@link ChangeMaterializeTx#materializeOne}（单事务）。</p>
 */
@Component
public class ChangeMaterializer {

    private static final Logger log = LoggerFactory.getLogger(ChangeMaterializer.class);

    private final ChangeEventMapper mapper;
    private final ChangeDueQueryService dueQuery;
    private final ChangeMaterializeTx tx;
    private final SplitMaterializationOrchestrator splitOrchestrator;

    public ChangeMaterializer(ChangeEventMapper mapper, ChangeDueQueryService dueQuery,
                              ChangeMaterializeTx tx, SplitMaterializationOrchestrator splitOrchestrator) {
        this.mapper = mapper;
        this.dueQuery = dueQuery;
        this.tx = tx;
        this.splitOrchestrator = splitOrchestrator;
    }

    /** 启动即补一轮：服务重启期间错过的生效日要立刻补上。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        sweep();
    }

    /** 每分钟扫描一次。幂等性由 materialized_at / 租约保证，多实例并发也安全。 */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void sweep() {
        List<String> tenantIds;
        try {
            tenantIds = mapper.selectActiveTenantIds();
        } catch (Exception e) {
            log.warn("物化调度：读取租户列表失败，本轮跳过：{}", e.toString());
            return;
        }

        int total = 0;
        for (String tenantId : tenantIds) {
            // ⚠️ 必须在调用前设置：RLS 切面在进入 @Transactional 方法体**之前**
            // 就读取 TenantContext 并执行 SET LOCAL。在方法体里设置已经太晚 ——
            // 表现为"租户找到了，但一条待物化工单都查不到"（2026-11-06 实测）。
            TenantContext.set(tenantId);
            try {
                List<Map<String, Object>> due = dueQuery.loadDue(tenantId);
                for (Map<String, Object> change : due) {
                    String changeId = str(change, "changeId");
                    String changeType = str(change, "changeType");
                    // 事务体在结束时清掉 TenantContext；下一条变更进入 RLS 切面前必须重新设置，
                    // 否则同一租户的第二条到期工单会因"缺少租户上下文"直接失败。
                    TenantContext.set(tenantId);
                    try {
                        if ("SPLIT".equals(changeType)) {
                            total += splitOrchestrator.materialize(tenantId, changeId);
                        } else {
                            total += tx.materializeOne(tenantId, changeId);
                        }
                    } catch (Exception e) {
                        // 只影响这一条；下一轮 sweep 会重试（SPLIT 的租约过期后自动恢复）
                        log.error("物化工单失败 change_id={} type={}：{} {}",
                                changeId, changeType, e.getMessage(),
                                (e instanceof BizException be ? be.getDetail() : ""));
                    } finally {
                        TenantContext.clear();
                    }
                }
            } catch (Exception e) {
                log.error("物化租户 {} 失败：{}", tenantId, e.toString());
            } finally {
                TenantContext.clear();
            }
        }
        if (total > 0) {
            log.info("物化完成：本轮落库 {} 条", total);
        }
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v == null ? null : String.valueOf(v);
    }
}
