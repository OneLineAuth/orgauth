/**
 * 任职域 infra 层（骨架）。
 *
 * <p>约定：实现 domain 的仓储接口，不得被 api/app 以外引用；不得引用其他域的 infra（R2）。
 * TODO：AssignmentMapper + XML（三场景谓词照抄 org_unit）、AssignmentRepository 继承
 * AbstractTemporalRepository。
 */
package com.orgauth.assign.infra;
