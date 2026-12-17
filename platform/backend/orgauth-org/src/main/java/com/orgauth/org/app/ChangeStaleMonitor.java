package com.orgauth.org.app;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.ChangeEventMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 24h 未物化告警：每小时扫描一次，超过阈值仍未落库的工单打 ERROR。
 *
 * <p>日志关键字 {@code STALE_CHANGE} 可直接接日志告警规则；
 * 控制台通过 {@code GET /api/v1/org-changes/stale} 展示同一份清单。</p>
 */
@Component
public class ChangeStaleMonitor {

    private static final Logger log = LoggerFactory.getLogger(ChangeStaleMonitor.class);

    private final ChangeEventMapper mapper;
    private final ChangeStaleQueryService queryService;
    private final int staleHours;

    public ChangeStaleMonitor(ChangeEventMapper mapper, ChangeStaleQueryService queryService,
                              @Value("${orgauth.change.stale-hours:24}") int staleHours) {
        this.mapper = mapper;
        this.queryService = queryService;
        this.staleHours = staleHours;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        sweep();
    }

    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 60_000L)
    public void sweep() {
        List<String> tenantIds;
        try {
            tenantIds = mapper.selectActiveTenantIds();
        } catch (Exception e) {
            log.warn("未物化扫描：读取租户列表失败，本轮跳过：{}", e.toString());
            return;
        }
        for (String tenantId : tenantIds) {
            TenantContext.set(tenantId);
            try {
                var stale = queryService.load(tenantId, staleHours);
                if (!stale.isEmpty()) {
                    log.error("STALE_CHANGE tenant={} count={} hours={} ids={}",
                            tenantId, stale.size(), staleHours,
                            stale.stream().map(ChangeStaleQueryService.StaleChange::changeNo).toList());
                }
            } catch (Exception e) {
                log.error("未物化扫描租户 {} 失败：{}", tenantId, e.toString());
            } finally {
                TenantContext.clear();
            }
        }
    }
}
