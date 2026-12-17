package com.orgauth.authz.app;

import com.orgauth.authz.infra.QuotaMapper;
import com.orgauth.authz.infra.QuotaRows;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * 配额**只读**查询（配额，契约 §5.4.3 / §5.4.10）。
 *
 * <p><b>本类只做 "peek"：绝不写库、绝不建桶。</b>
 * 这不是风格问题，是契约 §5.4.3 的硬要求：`/check` 会被 SDK 重试、网关重放、探活反复打，
 * 如果在这里 {@code ensureBucket}：</p>
 *
 * <ol>
 *   <li>每次探活都给租户建一批空桶（表膨胀，且 `used=0` 的桶会掩盖"本窗口从未使用"）；</li>
 *   <li><b>更糟</b>：建桶会把当时的 {@code policy.limit} 冻结成快照，于是"从未调用过的"窗口
 *       也锁死了一个 limit，后续调大不生效——直接破坏 §5.4.5（快照应由"第一次真实扣减"建立）。</li>
 * </ol>
 *
 * <p>因此本类**只注入 {@link QuotaMapper} 的读方法语义**：调用点只有
 * {@code selectPolicyExact} / {@code selectPolicyDefault} / {@code selectBucket}。
 * 写方法（{@code ensureBucket} / {@code consumeAtomic} / {@code insertConsume}）
 * 只允许出现在 {@code QuotaConsumeService}。</p>
 */
@Service
public class QuotaService {

    /**
     * 一次 peek 的结果。
     *
     * @param limit      生效上限：**桶存在时取桶的快照**，桶不存在时取 policy 的当前值（不冻结）
     * @param used       已用次数：桶不存在时为 0
     * @param windowKind DAY / MONTH
     * @param ruleLevel  命中的规则级别（1..4，见 §5.4.1 v2.12）：只用于日志/测试断言
     */
    public record Info(String principal, String actionCode, String toolName, String windowKind,
                       Instant windowStart, Instant windowEnd, long limit, long used,
                       boolean ambiguous, int ruleLevel) {

        public long remaining() {
            return QuotaWindow.remaining(limit, used);
        }

        public boolean wouldExceed() {
            return QuotaWindow.wouldExceed(limit, used);
        }

        /** 契约 §5.4.3 的 reason 正文格式：`<key> <used>/<limit>`。 */
        public String reasonDetail() {
            return actionCode + "/" + toolName + " " + used + "/" + limit;
        }
    }

    /** 第一版只支持这两个窗口（契约 §5.4.1）。顺序固定：DAY 先于 MONTH。 */
    static final List<String> SUPPORTED_WINDOWS = List.of(QuotaWindow.DAY, QuotaWindow.MONTH);

    private final QuotaMapper quotaMapper;
    private final ClockProvider clock;
    /** 窗口解析的唯一入口（契约 §5.4.12）：/check 与 consume 必须共用同一段代码。 */
    private final QuotaWindowResolver windowResolver;

    public QuotaService(QuotaMapper quotaMapper, ClockProvider clock,
                        QuotaWindowResolver windowResolver) {
        this.quotaMapper = quotaMapper;
        this.clock = clock;
        this.windowResolver = windowResolver;
    }

    /**
     * 显式"未启用配额"的实现：{@link #peek} 永远返回 null（= 无限制）。
     *
     * <p><b>只给被测/被裁剪的装配用</b>：生产走构造器注入真实实现，
     * 缺失会在启动期失败。它与"忘了装配"（传 null）不同——后者是 fail-closed
     * （`tool:*` 一律 DENY `QUOTA_UNSUPPORTED`），前者是"明确不启用"。</p>
     */
    public static QuotaService disabled() {
        return new QuotaService(null, null, null) {
            @Override
            public Info peek(String tenantId, String principal, String actionCode,
                             String toolName) {
                return null;
            }
        };
    }

    /**
     * 查一次配额状态（**只读**）。
     *
     * @param principal 契约 §5.4.1：`agent_id` 优先，否则 `subject.party_id`
     * @param toolName  可空；空串表示"按动作汇总"（与 V42 的 '' 约定一致）
     * @return 没有生效配额配置时返回 {@code null} —— 调用方**不得**据此 DENY
     *         （契约 §5.4.4 硬规则 4：未配置 = 无限制）
     */
    public Info peek(String tenantId, String principal, String actionCode, String toolName) {
        if (principal == null || principal.isBlank() || actionCode == null) {
            return null;
        }
        String tool = toolName == null ? "" : toolName;
        Instant now = clock.now();

        // 先判定"哪些窗口有配置"：既决定用哪个窗口，也决定 ambiguous 标记（契约 §5.4.10）
        // 窗口解析走唯一入口（契约 §5.4.12），禁止在这里再写一遍 DAY→MONTH
        QuotaWindowResolver.Resolution resolution = windowResolver.resolve(
                tenantId, principal, actionCode, tool, null);
        if (!resolution.found()) {
            return null;
        }
        boolean ambiguous = resolution.ambiguous();
        String windowKind = resolution.windowKind();
        QuotaRows.Policy policy = resolution.policy();

        Instant start = QuotaWindow.start(windowKind, now);
        Instant end = QuotaWindow.end(windowKind, start);

        // 桶的 tool_name 必须取**命中规则**的 tool_name，而不是请求里的工具名：
        // "按动作汇总"规则（tool_name=''）要跨工具累计，否则一个工具有一个桶，
        // "汇总"就退化成了"每个工具各给一份默认额度"（契约 §5.4.1 v2.12）。
        String bucketTool = policy.getToolName() == null ? "" : policy.getToolName();

        // 关键：只读桶，**不建桶**（见类注释）
        QuotaRows.Bucket bucket = quotaMapper.selectBucket(
                tenantId, principal, actionCode, bucketTool, windowKind, start);
        long used = bucket == null ? 0L : bucket.getUsed();
        // 桶存在 → 用桶里的快照（§5.4.5：本窗口内不随 policy 变）；桶不存在 → policy 当前值（不冻结）
        long limit = bucket == null ? policy.getLimitAmount() : bucket.getLimitAmount();
        return new Info(principal, actionCode, tool, windowKind, start, end, limit, used, ambiguous,
                resolution.level());
    }

    /** 精确规则优先，其次默认规则。 */
}
