/**
 * 任职域 app 层（骨架）。
 *
 * <p>约定：@Transactional 只能出现在这里（ArchUnit A4）。
 * TODO：AssignmentAppService —— 主职唯一（X01）、org_nature 冗余同步（N11）、
 * 调岗必须走 closeAndInsert 而不是 UPDATE。
 */
package com.orgauth.assign.app;
