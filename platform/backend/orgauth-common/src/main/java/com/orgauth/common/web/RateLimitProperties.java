package com.orgauth.common.web;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 简单内存限流配置：登录与 /check 分开计数，全部可配。
 *
 * <p><b>多节点（ADR-018 §4）</b>：计数在 JVM 内存，每节点各一份。{@code node-count}
 * 表示当前集群的 authz 实例数，实际阈值 = 每节点配置值 × node-count。例如 2 节点、
 * {@code check-per-minute=600000} 时，集群总阈值约 120 万/分钟（每节点仍是 60 万）。
 * 节点数变化必须同步改这个值并滚动重启；配置错了只会"更宽松/更严格"，不会误伤单请求。</p>
 */
@ConfigurationProperties(prefix = "orgauth.rate-limit")
public class RateLimitProperties {

    private boolean enabled = true;
    private int loginPerMinute = 10;

    /**
     * P0-3（性能基线 §7.1）：默认 120/min 会在生产集成第一天就被打成 429。
     * 新默认 600,000/min（≈10,000 req/s/API Key）高于单机实测能力（P0 修复后 fast
     * 峰值约 4,000 QPS）：正常流量不被误伤，仍然保留单机防护。生产按真实峰值调小/调大。
     */
    private int checkPerMinute = 600_000;

    /**
     * 集群实例数。实际阈值 = 上面的每节点值 × nodeCount（ADR-018 §4）。
     * 默认 1 保持单节点行为完全不变。
     */
    private int nodeCount = 1;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public int getLoginPerMinute() { return loginPerMinute; }
    public void setLoginPerMinute(int loginPerMinute) { this.loginPerMinute = loginPerMinute; }

    public int getCheckPerMinute() { return checkPerMinute; }
    public void setCheckPerMinute(int checkPerMinute) { this.checkPerMinute = checkPerMinute; }

    public int getNodeCount() { return nodeCount; }
    public void setNodeCount(int nodeCount) { this.nodeCount = nodeCount; }

    /** 每节点实际生效的登录阈值；nodeCount 非法时按 1 处理，绝不把阈值算成 0。 */
    public int effectiveLoginPerMinute() {
        return scale(loginPerMinute);
    }

    /** 每节点实际生效的 /check 阈值；nodeCount 非法时按 1 处理。 */
    public int effectiveCheckPerMinute() {
        return scale(checkPerMinute);
    }

    private int scale(int perNode) {
        long value = (long) perNode * Math.max(1, nodeCount);
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }
}
