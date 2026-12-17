/**
 * 鉴权域 infra 层（骨架）。
 *
 * <p>TODO：role / permission / role_permission / scope_policy / role_assignment 的 Mapper，
 * 以及 authz_decision_log 的批量写入（只追加，按月分区，DENY 全留 / ALLOW 采样）。
 *
 * <p>严禁：join org_unit 或 party。需要组织/人员信息走 API（§5），否则拆分时这段 SQL 会作废。
 */
package com.orgauth.authz.infra;
