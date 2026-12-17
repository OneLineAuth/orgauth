package com.orgauth.core.spi;

import com.orgauth.contract.tenant.TenantSnapshot;

import java.util.Optional;

/**
 * 租户/法人域对外契约（spi 的第二个示例）。
 *
 * <p>为什么租户信息也要走 spi，而不是直接查 tenant 表：
 * tenant 表在 orgauth_core 的 tenant 域，org 域没有权限访问（R2/R3）。
 * 而 policy_version（冻结包 B8）是鉴权缓存失效的版本键，几乎每个域都要读 ——
 * 越是高频共享的数据，越容易诱发"直接 JOIN 一下算了"。spi 是防止这种滑坡的闸门。
 */
public interface TenantQueryService {

    Optional<TenantSnapshot> findById(String tenantId);

    /**
     * 读取当前策略版本；调用方据此判断本地鉴权快照是否需要刷新。
     * 返回 long 而不是包装类型：版本号永远存在，返回 null 会让调用方写 if(null)。
     */
    long currentPolicyVersion(String tenantId);
}
