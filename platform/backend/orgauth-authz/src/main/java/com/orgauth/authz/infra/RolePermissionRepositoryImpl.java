package com.orgauth.authz.infra;

import com.orgauth.authz.domain.RolePermission;
import com.orgauth.authz.domain.RolePermissionRepository;
import com.orgauth.common.temporal.AbstractTemporalRepository;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

/**
 * role_permission 的仓储实现：只回答"怎么读一行 / 怎么闭一行 / 怎么插一行"。
 *
 * <p>时态写入的顺序（校验 → 塑形 → 插入）由 {@link AbstractTemporalRepository} 固化。
 * 复制角色时应用层调用 {@code insert(entity, effectiveFrom)}，不再出现手写 INSERT。</p>
 */
@Repository
public class RolePermissionRepositoryImpl extends AbstractTemporalRepository<RolePermission>
        implements RolePermissionRepository {

    private final RolePermissionMapper mapper;

    public RolePermissionRepositoryImpl(RolePermissionMapper mapper, TemporalWriteGuard guard,
                                        ClockProvider clock) {
        super("role_permission", guard, clock);
        this.mapper = mapper;
    }

    @Override
    protected Optional<RolePermission> loadOne(String entityId, TemporalQuery query) {
        return Optional.ofNullable(mapper.selectOne(TenantContext.require(), entityId, query));
    }

    @Override
    protected int casCloseCurrent(RolePermission current, Instant closingValidTo,
                                  Instant transactionNow, String actorId) {
        return mapper.casCloseCurrent(current.getTenantId(), current.getId(), current.getVersionNo(),
                closingValidTo, transactionNow, actorId);
    }

    @Override
    protected void insertRow(RolePermission row) {
        int affected = mapper.insertVersion(row);
        if (affected != 1) {
            throw new IllegalStateException("role_permission 插入未生效，affected=" + affected);
        }
    }
}
