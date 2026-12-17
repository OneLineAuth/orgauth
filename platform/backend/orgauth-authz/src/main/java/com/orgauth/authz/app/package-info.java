/**
 * 鉴权域 app 层（骨架）。
 *
 * <p>TODO：
 * <ul>
 *   <li>AuthzCheckAppService：/check 判定编排，目标 50ms；</li>
 *   <li>任何 role_* 写入后，同一事务内 tenant.policy_version + 1（冻结包 B8）。</li>
 * </ul>
 */
package com.orgauth.authz.app;
