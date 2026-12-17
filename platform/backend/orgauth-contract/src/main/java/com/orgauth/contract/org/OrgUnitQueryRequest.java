package com.orgauth.contract.org;

import java.time.Instant;

/**
 * 时态查询窗口（入参）—— 只允许 as_of / as_known_at 出现在 API 上（规范 §8.1）。
 *
 * <p>缺省规则（冻结包 §8.2）：
 * <ul>
 *   <li>都不传 → 当前态；</li>
 *   <li>只传 asOf → 业务时点；</li>
 *   <li>两个都传 → 审计举证（允许 asKnownAt &lt; asOf：先发生、后录入）；</li>
 *   <li>只传 asKnownAt → 400；asKnownAt &gt; now → 400。</li>
 * </ul>
 * 后两条的校验在 common 的 {@code TemporalQuery} 构造器里，api 层不重复实现。
 *
 * <p>⚠ 契约 §2 的 org-tree 还要求 view_code / parent_id / depth；
 * 这些都放在 {@code OrgTreeQuery} 的 TODO 里（本骨架未实现该端点），
 * 本 record 只承载"时间窗口"这一横切参数。
 */
public record OrgUnitQueryRequest(Instant asOf, Instant asKnownAt) {

    public static OrgUnitQueryRequest current() {
        return new OrgUnitQueryRequest(null, null);
    }
}
