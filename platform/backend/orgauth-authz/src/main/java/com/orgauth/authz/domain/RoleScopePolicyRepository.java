package com.orgauth.authz.domain;

import com.orgauth.common.temporal.TemporalRepository;

/**
 * 角色-范围策略关系的时态仓储。
 *
 * <p>复制角色时，每条"当前热行"都通过 {@link TemporalRepository#insert} 追加到新角色，
 * 历史版本（已闭合行）不会被带过去。</p>
 */
public interface RoleScopePolicyRepository extends TemporalRepository<RoleScopePolicy> {
}
