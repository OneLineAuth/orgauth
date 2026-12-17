/**
 * 任职域 domain 层（骨架）。
 *
 * <p>约定：纯 Java，不依赖 Spring Web / MyBatis（ArchUnit A3），也不依赖 app/infra。
 *
 * <p>核心不变量（实现时先写单测）：
 * <ol>
 *   <li>同一 party 在同一视图下只能有一条 SOLID 主职（X01 排他约束）；</li>
 *   <li>汇报关系不能成环（递归检测，纯内存即可测）；</li>
 *   <li>relationship_type 改类型 = 新建关系，不是修改（冻结包 §3.1）。</li>
 * </ol>
 */
package com.orgauth.assign.domain;
