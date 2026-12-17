package com.orgauth.authz.infra;

import com.orgauth.authz.domain.RoleScopePolicy;
import com.orgauth.authz.domain.RoleScopePolicyRepository;
import com.orgauth.common.temporal.AbstractTemporalRepository;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

/**
 * role_scope_policy 的仓储实现。
 *
 * <p>与 {@link RolePermissionRepositoryImpl} 逐行同构，替换点只有表名与 Mapper。
 * 复制时的"空 permission_id = 全部权限"语义由实体原样保留。</p>
 */
@Repository
public class RoleScopePolicyRepositoryImpl extends AbstractTemporalRepository<RoleScopePolicy>
        implements RoleScopePolicyRepository {

    private final RoleScopePolicyMapper mapper;

    public RoleScopePolicyRepositoryImpl(RoleScopePolicyMapper mapper, TemporalWriteGuard guard,
                                         ClockProvider clock) {
        super("role_scope_policy", guard, clock);
        this.mapper = mapper;
    }

    @Override
    protected Optional<RoleScopePolicy> loadOne(String entityId, TemporalQuery query) {
        return Optional.ofNullable(mapper.selectOne(TenantContext.require(), entityId, query));
    }

    @Override
    protected int casCloseCurrent(RoleScopePolicy current, Instant closingValidTo,
                                  Instant transactionNow, String actorId) {
        return mapper.casCloseCurrent(current.getTenantId(), current.getId(), current.getVersionNo(),
                closingValidTo, transactionNow, actorId);
    }

    @Override
    protected void insertRow(RoleScopePolicy row) {
        int affected = mapper.insertVersion(row);
        if (affected != 1) {
            throw new IllegalStateException("role_scope_policy 插入未生效，affected=" + affected);
        }
    }
}
