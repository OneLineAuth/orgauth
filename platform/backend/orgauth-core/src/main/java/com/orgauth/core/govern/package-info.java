/**
 * 审计 / 治理域（模块化单体四域之一）。
 *
 * <p>TODO：audit_log、authz_decision_log、org_change_event 状态机、org_change_impact_item。
 *
 * <p>两条不能破的规则：
 * <ol>
 *   <li>audit_log / authz_decision_log 只追加，不更新不删除（冻结包 §3.2）；</li>
 *   <li>变更执行器是唯一可以写 system-only 列（lifecycle_status / org_nature）的组件，
 *       它必须以 {@code WriteActor.CHANGE_EXECUTOR} 身份运行，否则会被 TemporalWriteGuard 拒绝。</li>
 * </ol>
 */
package com.orgauth.core.govern;
