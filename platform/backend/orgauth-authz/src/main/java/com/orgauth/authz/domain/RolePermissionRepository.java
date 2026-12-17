package com.orgauth.authz.domain;

import com.orgauth.common.temporal.TemporalRepository;

/**
 * 角色-权限关系的时态仓储。
 *
 * <p>应用层只允许通过 {@link TemporalRepository#insert} 追加授予关系，
 * 通过 {@link TemporalRepository#close} 回收关系；不得直接拼 INSERT/UPDATE。</p>
 */
public interface RolePermissionRepository extends TemporalRepository<RolePermission> {
}
