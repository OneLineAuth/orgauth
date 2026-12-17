package com.orgauth.org.app;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.ChangeEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * 重试的短事务：校验可物化 + 认领租约 / 释放租约。
 *
 * <p>拆出来是为了让 HTTP 调用不在数据库事务里，也避免
 * "物化失败后事务已 rollback-only、释放租约跟着回滚"。</p>
 */
@Service
public class ChangeRetryTx {

    private final ChangeEventMapper mapper;
    private final ClockProvider clock;

    public ChangeRetryTx(ChangeEventMapper mapper, ClockProvider clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional
    public RetryTarget prepare(String tenantId, String changeId) {
        Map<String, Object> due = mapper.selectDueChange(tenantId, changeId);
        if (due == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "该工单不在可物化状态（未生效 / 已物化 / 未到生效日）");
        }
        String changeType = str(due, "changeType");
        if (!"SPLIT".equals(changeType)) {
            int claimed = mapper.claimMaterializing(tenantId, changeId, clock.now());
            if (claimed != 1) {
                throw new BizException(KernelErrorCode.TEMPORAL_CONFLICT,
                        "该工单正在被其他实例物化，请稍后刷新");
            }
        }
        return new RetryTarget(changeId, changeType);
    }

    @Transactional
    public void release(String tenantId, String changeId) {
        mapper.clearMaterializing(tenantId, changeId, clock.now());
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? null : String.valueOf(v);
    }

    public record RetryTarget(String changeId, String changeType) {
    }
}
