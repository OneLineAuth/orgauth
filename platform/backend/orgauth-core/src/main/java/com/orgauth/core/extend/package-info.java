/**
 * 自定义字段域（模块化单体四域之一）。
 *
 * <p>TODO：custom_field_schema 的 schema 校验、ext JSONB 的写入前校验、
 * 与 org_unit.ext 的联动（冻结包 C08 / §7.2 I15）。
 *
 * <p>注意：本域不得 join org_unit / party —— 需要的数据走 core.spi（R3）。
 */
package com.orgauth.core.extend;
