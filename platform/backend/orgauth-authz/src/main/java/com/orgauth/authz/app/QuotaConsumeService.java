package com.orgauth.authz.app;

import com.orgauth.authz.infra.QuotaMapper;
import com.orgauth.authz.infra.QuotaRows;
import com.orgauth.common.time.ClockProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;

/**
 * 配额扣减（配额，契约 §5.4.2 / §5.4.6）。
 *
 * <p><b>三个不可调换的步骤</b>：</p>
 * <ol>
 *   <li><b>幂等回读在扣减之前</b>：先 {@code selectConsume}，命中就返回**首次**结果
 *       （含 {@code remaining_after}），**不再走** {@code ensureBucket}/{@code consumeAtomic}。
 *       反过来做（先扣后查）等于"重试就多扣一次"，而重试恰恰是最常见的行为。</li>
 *   <li><b>无配置 → 409 {@code QUOTA_NOT_CONFIGURED}</b>：不是 DENY、不是 200。
 *       调用方明确要扣、却被告知规则不存在 —— 这是配置错误，不是"用完"。</li>
 *   <li><b>流水与扣减同事务</b>：{@code consumeAtomic} 与 {@code insertConsume} 必须在一个事务里，
 *       否则会出现"扣了钱没流水"或"有流水没扣"，对账时无解。</li>
 * </ol>
 *
 * <p><b>为什么 {@code insertConsume} 冲突要回滚后回读</b>：并发同 {@code request_id} 时，
 * 唯一键会让第二个事务失败；此时正确的返回是"和第一次一样的结果"，而不是报错——
 * 用 {@link #consume} 外层捕获 {@link DataIntegrityViolationException} 再回读即可。</p>
 */
@Service
public class QuotaConsumeService {

    public enum Outcome {
        /** 扣减成功（或幂等重放）。 */
        CONSUMED,
        /** 已达上限。 */
        EXCEEDED,
        /** 该键没有配额配置（仅 consume 返回；/check 视为无限制）。 */
        NOT_CONFIGURED,
        /** 参数不合法。 */
        INVALID
    }

    /**
     * @param used      扣减后的 used（幂等重放时是**首次**的 used）
     * @param remaining 扣减后的 remaining（同上）
     */
    public record Result(Outcome outcome, long used, long remaining, String reason,
                         String windowKind, java.time.Instant windowStart) {

        /** 便捷构造：不关心窗口的场景（失败分支）。 */
        public Result(Outcome outcome, long used, long remaining, String reason) {
            this(outcome, used, remaining, reason, null, null);
        }

        public boolean consumed() {
            return outcome == Outcome.CONSUMED;
        }
    }

    private final QuotaMapper quotaMapper;
    private final ClockProvider clock;
    private final TransactionRunner transactionRunner;
    /** 窗口解析的唯一入口（契约 §5.4.12）：与 /check 共用同一段代码。 */
    private final QuotaWindowResolver windowResolver;

    /**
     * 事务执行器（**不能**用 {@code @Transactional} 标在私有/同类调用方法上——自调用会绕过代理，
     * 注解形同虚设，事务根本不会开）。生产实现见 {@code QuotaTransactionConfig}；测试传直接执行版。
     */
    @FunctionalInterface
    public interface TransactionRunner {
        /** 泛型方法无法用 lambda 实现，这里只服务 Result，签名保持具体类型。 */
        Result inTransaction(java.util.function.Supplier<Result> work);
    }

    public QuotaConsumeService(QuotaMapper quotaMapper, ClockProvider clock,
                               TransactionRunner transactionRunner,
                               QuotaWindowResolver windowResolver) {
        this.quotaMapper = quotaMapper;
        this.clock = clock;
        this.transactionRunner = transactionRunner;
        this.windowResolver = windowResolver;
    }

    /**
     * 幂等扣减（对外入口）。
     *
     * <p>只用一层 {@code catch}：并发同 {@code request_id} 会让内部事务因唯一键失败，
     * 此时回读首次结果即可——**不能**把冲突当成错误返回，调用方重试是合法行为。</p>
     */
    public Result consume(String tenantId, String requestId, String principal, String actionCode,
                          String toolName, String windowKind, long amount) {
        try {
            return transactionRunner.inTransaction(() -> consumeInTransaction(
                    tenantId, requestId, principal, actionCode, toolName, windowKind, amount));
        } catch (DataIntegrityViolationException duplicate) {
            // 并发同 request_id：对方先写成了流水，我方事务已整体回滚（used 的 +1 也撤销）。
            // 此时**必须回读对方那条**并返回它的 used/remaining —— 不能抛错（客户端会看到
            // "扣失败但钱已扣"，计费系统最忌讳），也不能再扣一次。
            // 依赖 MyBatis-Spring 把 SQL 唯一键冲突翻译成 DataIntegrityViolationException；
            // 若将来换了执行器导致未翻译，这条会退化成 500，真库并发用例会先发现。
            //
            // 为什么重读**一定**读得到（这条让逻辑闭合，别改成"读不到就再扣一次"）：
            // PostgreSQL 的唯一索引在并发插入时会阻塞后到者，直到先到者提交或回滚；
            // 因此 A 收到唯一键冲突时，B 必然已经提交（B 若回滚，A 的插入会成功、不冲突）。
            // 在 READ COMMITTED 下，回滚后重读一定能看到 B 的行。
            // 而"读不到就重试扣减"会在 B 回滚的窗口里二次扣减——正是这条推理要防的。
            QuotaRows.Consume replay = quotaMapper.selectConsume(tenantId, requestId);
            if (replay != null) {
                return new Result(Outcome.CONSUMED, replay.getUsedAfter(),
                        replay.getRemainingAfter(), null, replay.getWindowKind(), replay.getWindowStart());
            }
            throw duplicate;
        }
    }

    /**
     * **只读**回放：取首次扣减流水（不扣减、不建桶、不写流水）。
     *
     * <p>给工具网关的 {@code REPLAYED} 分支用：执行台账只记了 {@code quota_used_after}，
     * 而契约 §5.4.6 要求"同一 {@code request_id} 两次回包逐字段相同"，
     * {@code remaining_after} 必须取**首次流水**，不能用当前桶现值现算（并发下会漂移）。</p>
     *
     * @return 没有该 {@code request_id} 的流水时返回 {@code null}（不猜、不补 0）
     */
    public Result findConsumed(String tenantId, String requestId) {
        if (tenantId == null || tenantId.isBlank() || requestId == null || requestId.isBlank()) {
            return null;
        }
        QuotaRows.Consume row = quotaMapper.selectConsume(tenantId, requestId);
        if (row == null) {
            return null;
        }
        return new Result(Outcome.CONSUMED, row.getUsedAfter(), row.getRemainingAfter(), null,
                row.getWindowKind(), row.getWindowStart());
    }

    private Result consumeInTransaction(String tenantId, String requestId, String principal,
                                          String actionCode, String toolName, String windowKind,
                                          long amount) {
        // ① 参数校验（在任何读写之前）
        if (tenantId == null || tenantId.isBlank()
                || requestId == null || requestId.isBlank()
                || principal == null || principal.isBlank()
                || actionCode == null || actionCode.isBlank()
                || amount <= 0) {
            return new Result(Outcome.INVALID, 0, 0, "参数不合法：request_id/principal/action_code/amount");
        }
        // ② 幂等回读：命中就直接回首次结果，不再扣减（顺序不可换）
        QuotaRows.Consume replay = quotaMapper.selectConsume(tenantId, requestId);
        if (replay != null) {
            return new Result(Outcome.CONSUMED, replay.getUsedAfter(), replay.getRemainingAfter(),
                    null, replay.getWindowKind(), replay.getWindowStart());
        }

        String tool = toolName == null ? "" : toolName;
        // 窗口解析走唯一入口（契约 §5.4.12）：显式给出就只认它；省略则按 DAY → MONTH 解析。
        // 显式给出但该窗口无 policy → NOT_CONFIGURED（**不回退**到另一个窗口，否则"显式"没意义）
        QuotaWindowResolver.Resolution resolution;
        try {
            resolution = windowResolver.resolve(tenantId, principal, actionCode, tool, windowKind);
        } catch (IllegalArgumentException e) {
            return new Result(Outcome.INVALID, 0, 0, e.getMessage());
        }
        if (!resolution.found()) {
            return new Result(Outcome.NOT_CONFIGURED, 0, 0,
                    "QUOTA_NOT_CONFIGURED: " + actionCode + "/" + tool);
        }
        String kind = resolution.windowKind();
        QuotaRows.Policy policy = resolution.policy();
        // 桶/流水的 tool_name 取**命中规则**的（汇总规则为 ''），不能取请求里的工具名：
        // 否则"按动作汇总"会退化成"每个工具各一份默认额度"（契约 §5.4.1 v2.12）。
        String bucketTool = policy.getToolName() == null ? "" : policy.getToolName();

        // ④ 建桶（limit 快照在此建立，只此一处）+ 原子扣减
        Instant start = QuotaWindow.start(kind, clock.now());
        quotaMapper.ensureBucket(tenantId, principal, actionCode, bucketTool, kind, start,
                policy.getLimitAmount());
        int updated = quotaMapper.consumeAtomic(tenantId, principal, actionCode, bucketTool, kind,
                start, amount);

        QuotaRows.Bucket bucket = quotaMapper.selectBucket(tenantId, principal, actionCode, bucketTool,
                kind, start);
        long used = bucket == null ? amount : bucket.getUsed();
        // limit 取**桶**的快照（§5.4.5），不取 policy：policy 调大调小都不影响本窗口
        long limit = bucket == null ? policy.getLimitAmount() : bucket.getLimitAmount();

        if (updated == 0) {
            return new Result(Outcome.EXCEEDED, used, QuotaWindow.remaining(limit, used),
                    "QUOTA_EXCEEDED: " + actionCode + "/" + tool + " " + used + "/" + limit);
        }

        // ⑤ 流水与扣减同事务（本方法整体在一个事务里）
        quotaMapper.insertConsume(new QuotaRows.ConsumeRecord(tenantId, requestId, principal,
                actionCode, bucketTool, kind, start, amount, used, QuotaWindow.remaining(limit, used)));
        return new Result(Outcome.CONSUMED, used, QuotaWindow.remaining(limit, used), null,
                kind, start);
    }

    /** 便于日志/审计：把窗口类型规范化成大写（非法值返回原样，由调用方决定怎么记）。 */
    static String safeKind(String windowKind) {
        return windowKind == null ? "" : windowKind.trim().toUpperCase(Locale.ROOT);
    }
}
