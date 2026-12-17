package com.orgauth.contract.authz;

import java.time.Instant;

/**
 * 判定时点上下文（双时间轴）—— 契约 §7 / 架构 §6.1。
 *
 * <p>asOf（业务时间）与 asKnownAt（认知时间）必须**同时**出现在 /check 请求里：
 * 鉴权结论是"哪一天的组织形态 + 截至哪天我们已知的信息"的函数。
 * 缺了 asKnownAt，历史补录场景下就会用今天的认知去判昨天的权限 —— 审计时无法自证。
 */
public record AuthzContext(Instant asOf, Instant asKnownAt) {
}
