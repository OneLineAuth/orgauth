package com.orgauth.sdk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本地策略快照：中心不可用时的降级依据。
 *
 * <p><b>为什么降级期必须 Fail-closed</b>：快照是"某一版策略"的副本，必然落后于中心。
 * 如果快照里查不到某人的授权，正确的结论是"不知道"，而不是"允许"。
 * 本类只回答"快照里明确有的授权"，查不到一律返回 empty，由 {@link OrgAuthClient} 转成 DENY。</p>
 *
 * <p><b>为什么带 version</b>：快照与中心策略版本必须可对账。SDK 恢复后要把降级期用过的版本
 * 批量补报到决策日志，否则审计会发现"有一段时间的判定没有任何记录"（冻结包 §6.1）。</p>
 */
public final class PolicySnapshot {

    private final String policyVersion;
    private final Map<String, List<CheckResult.RowFilter>> grants;

    private PolicySnapshot(String policyVersion, Map<String, List<CheckResult.RowFilter>> grants) {
        this.policyVersion = policyVersion;
        this.grants = grants;
    }

    public static PolicySnapshot empty() {
        return new PolicySnapshot(null, Map.of());
    }

    public static Builder builder(String policyVersion) {
        return new Builder(policyVersion);
    }

    /** 快照版本；{@code null} 表示从未同步过。 */
    public String getPolicyVersion() {
        return policyVersion;
    }

    /** 查快照里的明确授权；查不到返回 empty（调用方必须按 Fail-closed 处理）。 */
    public Optional<List<CheckResult.RowFilter>> find(String partyId, String action) {
        return Optional.ofNullable(grants.get(key(partyId, action)));
    }

    private static String key(String partyId, String action) {
        return partyId + '|' + action;
    }

    public static final class Builder {

        private final String policyVersion;
        private final Map<String, List<CheckResult.RowFilter>> grants = new HashMap<>();

        private Builder(String policyVersion) {
            this.policyVersion = policyVersion;
        }

        public Builder grant(String partyId, String action, List<CheckResult.RowFilter> rowFilters) {
            grants.put(key(partyId, action), new ArrayList<>(rowFilters));
            return this;
        }

        public PolicySnapshot build() {
            return new PolicySnapshot(policyVersion, Map.copyOf(grants));
        }
    }
}
