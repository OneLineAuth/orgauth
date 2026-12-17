package com.orgauth.authz.app;

import com.orgauth.authz.infra.QuotaMapper;
import com.orgauth.authz.infra.QuotaRows;
import org.springframework.stereotype.Component;

/**
 * 配额规则与窗口类型的**唯一**解析入口（契约 §5.4.12 + §5.4.1 v2.12）。
 *
 * <p><b>为什么必须是唯一一处</b>：{@code /check} 与 {@code consume} 对同一个请求必须得出
 * 同一个窗口、同一条规则。如果两处各写一遍"先 DAY 再 MONTH"或"先精确再默认"，迟早一处改了
 * 另一处没改，结果就是"判定说还有额度、扣减说没规则"——这类不一致极难在单接口测试里发现。</p>
 *
 * <p><b>规则的四级顺序（v2.12，逐级查找、第一个命中即用）</b>：</p>
 * <ol>
 *   <li>{@code (principal, tool_name)} —— 某主体对某工具的专属规则；</li>
 *   <li>{@code (principal, '')} —— 某主体的"按动作汇总"规则；</li>
 *   <li>{@code (NULL, tool_name)} —— 所有主体共享的工具规则；</li>
 *   <li>{@code (NULL, '')} —— 所有主体共享的"按动作汇总"规则。</li>
 * </ol>
 * <p>主体优先于工具：个人化的规则比通用规则更该生效；同为主体维度时指定工具 > 汇总。
 * 每个 {@code window_kind} 内各走一遍四级——所以"DAY 只有汇总规则、MONTH 有专属规则"时，
 * 固定顺序 DAY → MONTH 会先命中 DAY 的汇总规则（契约 §5.4.10 的窗口优先级不受影响）。</p>
 *
 * <p>解析规则（§5.4.10 / §5.4.12）：显式给出窗口类型时只查该窗口（无 policy 也算解析成功，
 * 由调用方报 {@code NOT_CONFIGURED}）；省略时按 <b>DAY → MONTH</b> 取第一个有 policy 的，
 * 两个都有 → {@code ambiguous=true}；都没有 → {@code windowKind=null}。</p>
 *
 * <p><b>依赖方向</b>：本类只依赖 {@link QuotaMapper}；{@code QuotaService} 与
 * {@code QuotaConsumeService} 都依赖本类，二者之间没有依赖。</p>
 */
@Component
public class QuotaWindowResolver {

    /** 四级解析：1 = 主体+工具，2 = 主体汇总，3 = 共享工具，4 = 共享汇总；0 = 未命中。 */
    public static final int LEVEL_PRINCIPAL_TOOL = 1;
    public static final int LEVEL_PRINCIPAL_ACTION = 2;
    public static final int LEVEL_SHARED_TOOL = 3;
    public static final int LEVEL_SHARED_ACTION = 4;
    public static final int LEVEL_NONE = 0;

    /**
     * 解析结果。
     *
     * @param windowKind 命中的窗口类型；全部未命中为 {@code null}
     * @param policy     命中的配置；该窗口无配置为 {@code null}
     * @param ambiguous  DAY 与 MONTH 同时命中（契约 §5.4.10：只标记，不合并、不取更严）
     * @param level      命中的规则级别（1..4；未命中 0）。仅用于日志/测试断言，不是对外契约字段
     */
    public record Resolution(String windowKind, QuotaRows.Policy policy, boolean ambiguous,
                             int level) {

        public boolean found() {
            return windowKind != null && policy != null;
        }
    }

    private final QuotaMapper quotaMapper;

    public QuotaWindowResolver(QuotaMapper quotaMapper) {
        this.quotaMapper = quotaMapper;
    }

    /**
     * @param explicitKind 显式窗口类型；{@code null}/空白 表示省略，按 DAY → MONTH 解析
     * @throws IllegalArgumentException 显式给出的窗口类型非法（调用方应转 400）
     */
    public Resolution resolve(String tenantId, String principal, String actionCode,
                              String toolName, String explicitKind) {
        String tool = toolName == null ? "" : toolName;

        if (explicitKind != null && !explicitKind.isBlank()) {
            // 显式给出就只认它：无 policy 也不回退到另一个窗口（否则"显式"就没意义了）
            String kind = QuotaWindow.normalize(explicitKind);
            Lookup lookup = findPolicy(tenantId, principal, actionCode, tool, kind);
            return new Resolution(kind, lookup.policy(), false, lookup.level());
        }

        Lookup day = findPolicy(tenantId, principal, actionCode, tool, QuotaWindow.DAY);
        Lookup month = findPolicy(tenantId, principal, actionCode, tool, QuotaWindow.MONTH);
        if (day.policy() != null && month.policy() != null) {
            // 契约 §5.4.10：固定 DAY > MONTH，只标记 ambiguous，不合并、不取更严
            return new Resolution(QuotaWindow.DAY, day.policy(), true, day.level());
        }
        if (day.policy() != null) {
            return new Resolution(QuotaWindow.DAY, day.policy(), false, day.level());
        }
        if (month.policy() != null) {
            return new Resolution(QuotaWindow.MONTH, month.policy(), false, month.level());
        }
        return new Resolution(null, null, false, LEVEL_NONE);
    }

    /**
     * 单个窗口内的四级查找。**顺序不可调换**：主体优先于工具，同主体下越具体越优先。
     *
     * <p>tool 为空串时，1/2 与 3/4 互相重合——此时按最普遍的一级（1、3）记录即可，
     * 不重复查库。</p>
     */
    private Lookup findPolicy(String tenantId, String principal, String actionCode,
                              String tool, String windowKind) {
        // 级 1：(principal, tool)
        QuotaRows.Policy policy = quotaMapper.selectPolicyExact(
                tenantId, principal, actionCode, tool, windowKind);
        if (policy != null) {
            return new Lookup(policy, LEVEL_PRINCIPAL_TOOL);
        }
        if (!tool.isEmpty()) {
            // 级 2：(principal, '') —— 该主体的"按动作汇总"
            policy = quotaMapper.selectPolicyExact(tenantId, principal, actionCode, "", windowKind);
            if (policy != null) {
                return new Lookup(policy, LEVEL_PRINCIPAL_ACTION);
            }
        }
        // 级 3：(NULL, tool)
        policy = quotaMapper.selectPolicyDefault(tenantId, actionCode, tool, windowKind);
        if (policy != null) {
            policy.setDefaultRule(true);
            return new Lookup(policy, LEVEL_SHARED_TOOL);
        }
        if (!tool.isEmpty()) {
            // 级 4：(NULL, '') —— 所有主体共享的"按动作汇总"
            policy = quotaMapper.selectPolicyDefault(tenantId, actionCode, "", windowKind);
            if (policy != null) {
                policy.setDefaultRule(true);
                return new Lookup(policy, LEVEL_SHARED_ACTION);
            }
        }
        return new Lookup(null, LEVEL_NONE);
    }

    private record Lookup(QuotaRows.Policy policy, int level) {
    }
}
