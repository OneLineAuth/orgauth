package com.orgauth.contract.org;

import java.time.Instant;
import java.util.List;

/**
 * 组织树响应 —— 契约 §2：
 * {@code { nodes, as_of, as_known_at, policy_version }}。
 *
 * <p>为什么回带 policy_version：前端缓存与 SDK 对账都用它（冻结包 B8）。
 * 树数据与策略版本必须是同一次读取的快照，否则会出现"按旧树渲染、按新策略判权"的错位。
 *
 * <p>as_of / as_known_at 回带的是"服务端实际使用的窗口"而不是客户端传值：
 * 客户端不传时后端取当前时间，回带能让前端时间轴面板显示一致的时间，
 * 也便于排障时确认"这条数据是按哪个时点算的"。
 */
public record OrgTreeResponse(
        List<OrgTreeNode> nodes,
        Instant asOf,
        Instant asKnownAt,
        long policyVersion
) {
}
