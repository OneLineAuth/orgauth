/**
 * 鉴权域 domain 层（骨架）。
 *
 * <p>判定逻辑必须是可以脱离 Spring 单测的纯函数：
 * 输入（subject, resource, context_attributes, policy snapshot）→ 输出（ALLOW/DENY + reason）。
 *
 * <p>为什么强调纯函数：权限判定的边界条件最容易出错（范围继承、视图合法性、Fail-closed），
 * 这类逻辑只有在没有容器、没有数据库的测试里才能被穷举。
 */
package com.orgauth.authz.domain;
