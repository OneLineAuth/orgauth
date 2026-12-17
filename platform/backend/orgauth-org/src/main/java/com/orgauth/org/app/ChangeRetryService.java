package com.orgauth.org.app;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.ChangeEventMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 物化失败/未物化的人工重试入口（物化可靠性）。
 *
 * <p>与自动驱动器共用同一个事务体，不复制业务逻辑；
 * 非 SPLIT 先认领租约，避免与定时 sweep 并发重写。</p>
 */
@Service
public class ChangeRetryService {

    private static final Logger log = LoggerFactory.getLogger(ChangeRetryService.class);

    private final ChangeRetryTx tx;
    private final ChangeMaterializeTx materializeTx;
    private final SplitMaterializationOrchestrator splitOrchestrator;

    public ChangeRetryService(ChangeRetryTx tx, ChangeMaterializeTx materializeTx,
                              SplitMaterializationOrchestrator splitOrchestrator) {
        this.tx = tx;
        this.materializeTx = materializeTx;
        this.splitOrchestrator = splitOrchestrator;
    }

    public Result retry(String tenantId, String changeId) {
        TenantContext.set(tenantId);
        try {
            ChangeRetryTx.RetryTarget target = tx.prepare(tenantId, changeId);
            int affected = 0;
            try {
                if ("SPLIT".equals(target.changeType())) {
                    affected = splitOrchestrator.materialize(tenantId, changeId);
                } else {
                    affected = materializeTx.materializeOne(tenantId, changeId);
                }
            } finally {
                if (!"SPLIT".equals(target.changeType())) {
                    // materializeOne 内部会 clear TenantContext；释放租约前必须重新设置，
                    // 否则 RLS 让 UPDATE 命中 0 行，租约会一直挂到 10 分钟过期。
                    TenantContext.set(tenantId);
                    tx.release(tenantId, changeId);
                }
            }
            if (affected == 0) {
                throw new BizException(KernelErrorCode.TEMPORAL_CONFLICT,
                        "该工单已被其他实例物化或不在可物化状态");
            }
            log.info("人工重试物化完成 tenant={} change_id={} type={}", tenantId, changeId,
                    target.changeType());
            return new Result(changeId, target.changeType(), true);
        } finally {
            TenantContext.clear();
        }
    }

    public record Result(String changeId, String changeType, boolean materialized) {
    }
}
