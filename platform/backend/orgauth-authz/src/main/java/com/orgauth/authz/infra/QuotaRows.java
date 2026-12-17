package com.orgauth.authz.infra;

import java.time.Instant;

/** 配额相关行对象（配额）。集中放在一个文件里，避免三个只有 getter/setter 的碎片类。 */
public final class QuotaRows {

    private QuotaRows() {
    }

    /** {@code quota_policy} 行（配置）。 */
    public static class Policy {
        private String quotaPolicyId;
        private String principal;
        private String actionCode;
        private String toolName;
        private String windowKind;
        private long limitAmount;
        /** 命中的是默认规则（principal IS NULL）还是精确规则——决定审计里怎么解释。 */
        private boolean defaultRule;

        public String getQuotaPolicyId() { return quotaPolicyId; }
        public void setQuotaPolicyId(String v) { this.quotaPolicyId = v; }

        public String getPrincipal() { return principal; }
        public void setPrincipal(String v) { this.principal = v; }

        public String getActionCode() { return actionCode; }
        public void setActionCode(String v) { this.actionCode = v; }

        public String getToolName() { return toolName; }
        public void setToolName(String v) { this.toolName = v; }

        public String getWindowKind() { return windowKind; }
        public void setWindowKind(String v) { this.windowKind = v; }

        public long getLimitAmount() { return limitAmount; }
        public void setLimitAmount(long v) { this.limitAmount = v; }

        public boolean isDefaultRule() { return defaultRule; }
        public void setDefaultRule(boolean v) { this.defaultRule = v; }
    }

    /** {@code quota_bucket} 行（计数器）。 */
    public static class Bucket {
        private long used;
        private long limitAmount;

        public long getUsed() { return used; }
        public void setUsed(long v) { this.used = v; }

        public long getLimitAmount() { return limitAmount; }
        public void setLimitAmount(long v) { this.limitAmount = v; }
    }

    /** {@code quota_consume} 行（流水，幂等回读用）。 */
    public static class Consume {
        private long usedAfter;
        private long remainingAfter;
        /** 首次流水所属窗口（契约 §5.4.6：重放要回这一组，不取本次请求的窗口）。 */
        private String windowKind;
        private Instant windowStart;

        public long getUsedAfter() { return usedAfter; }
        public void setUsedAfter(long v) { this.usedAfter = v; }

        public long getRemainingAfter() { return remainingAfter; }
        public void setRemainingAfter(long v) { this.remainingAfter = v; }

        public String getWindowKind() { return windowKind; }
        public void setWindowKind(String v) { this.windowKind = v; }

        public Instant getWindowStart() { return windowStart; }
        public void setWindowStart(Instant v) { this.windowStart = v; }
    }

    /** 一次扣减要写入的流水字段。 */
    public record ConsumeRecord(String tenantId, String requestId, String principal,
                                String actionCode, String toolName, String windowKind,
                                Instant windowStart, long amount, long usedAfter,
                                long remainingAfter) {
    }
}
