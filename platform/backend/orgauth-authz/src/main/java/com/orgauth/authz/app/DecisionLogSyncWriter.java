package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.DecisionLogEntry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 单条同步落库（ADR-018 §3 的降级通道）。
 *
 * <p>必须用 {@code REQUIRES_NEW}：调用点通常在一个已经开启的判定事务里
 * （{@code AuthorizationAppService.check}），队列满时不能让这条审计跟着业务事务
 * 一起回滚；独立事务提交后，即使外层回滚，日志也已经在库里。</p>
 */
@Component
public class DecisionLogSyncWriter {

    private final AuthzDecisionLogMapper mapper;

    public DecisionLogSyncWriter(AuthzDecisionLogMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void write(DecisionLogEntry entry) {
        DecisionLogWriter.insertDirect(mapper, entry);
    }
}
