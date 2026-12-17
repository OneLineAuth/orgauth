/**
 * 租户 / 法人域（模块化单体四域之一）。
 *
 * <p>分层固定为 api / app / domain / infra（规范 §2），包名不允许自创。
 * 本域对外只暴露 {@code core.spi.TenantQueryService}，其它域不得访问 {@code core.tenant.infra}。
 *
 * <p>TODO：tenant / legal_entity / module_registry / tenant_module_license 的实体与仓储。
 */
package com.orgauth.core.tenant;
