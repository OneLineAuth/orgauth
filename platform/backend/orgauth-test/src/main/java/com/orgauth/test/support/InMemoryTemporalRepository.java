package com.orgauth.test.support;

import com.orgauth.common.temporal.TemporalEntity;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.common.temporal.AbstractTemporalRepository;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 内存版时态仓储：让"时态写入内核"可以在没有数据库、没有 Spring 的情况下被精确测试。
 *
 * <p><b>为什么值得造一个（而不是所有内核测试都打 Testcontainers）：</b>
 * 我们要验证的是<b>写入顺序与时间轴语义</b>（闭合 vs 切分、CAS 冲突、空区间），
 * 这些性质与"数据库是 PG 还是别的"无关。放进内存后，测试可以：
 * ① 把时钟拨到"未来生效"再拨回来，精确构造计划态翻转；
 * ② 在两个线程里卡在同一点，稳定复现 CAS 冲突（真库上做这个经常 flaky）；
 * ③ 毫秒级运行，能进每次提交的必跑集合。
 * 真库仍然要测（GiST 排他约束、RLS、infinity 类型处理），那是另一组 Testcontainers 测试。
 *
 * <p>CAS 的实现刻意 <b>synchronized</b>：模拟数据库"同一行只有一个事务能闭合"的原子性。
 * 如果这里是普通 if，测试会"偶尔通过"，反而掩盖真实竞态。
 *
 * <p>注意它不是生产代码：没有租户隔离、没有 RLS、没有事务。放在 orgauth-test 模块，
 * 只允许测试依赖它。
 */
public class InMemoryTemporalRepository<T extends TemporalEntity> extends AbstractTemporalRepository<T> {

    private final Map<String, List<T>> rows = new ConcurrentHashMap<>();

    /** 并发测试用：在 CAS 之前执行，让多个线程稳定地卡在同一时序点上。 */
    private volatile Runnable beforeCloseHook = () -> {
    };

    public InMemoryTemporalRepository(String table, TemporalWriteGuard guard, ClockProvider clock) {
        super(table, guard, clock);
    }

    public void setBeforeCloseHook(Runnable hook) {
        this.beforeCloseHook = hook == null ? () -> {
        } : hook;
    }

    /** 某个实体的全部版本行（按版本号升序），断言用。 */
    public List<T> versionsOf(String entityId) {
        return rows.getOrDefault(entityId, List.of()).stream()
                .sorted(Comparator.comparingInt(TemporalEntity::getVersionNo))
                .toList();
    }

    /** 某个业务时点上的"当前行"条数：用于断言 A3（翻转后任一时点 count = 1）。 */
    public long countHotAt(String entityId, Instant asOf) {
        return rows.getOrDefault(entityId, List.of()).stream()
                .filter(r -> r.isHot() && r.isValidAt(asOf))
                .count();
    }

    @Override
    protected Optional<T> loadOne(String entityId, TemporalQuery query) {
        return rows.getOrDefault(entityId, List.of()).stream()
                .filter(row -> matches(row, query))
                .max(Comparator.comparingInt(TemporalEntity::getVersionNo));
    }

    @Override
    protected int casCloseCurrent(T current, Instant closingValidTo, Instant transactionNow, String actorId) {
        beforeCloseHook.run();

        synchronized (this) {
            Optional<T> hot = rows.getOrDefault(current.getId(), List.of()).stream()
                    .filter(TemporalEntity::isHot)
                    .findFirst();

            // 已被别的线程闭合，或版本号已推进 → 等价于 UPDATE 影响 0 行
            if (hot.isEmpty() || hot.get().getVersionNo() != current.getVersionNo()) {
                return 0;
            }

            T row = hot.get();
            // 与内核约定一致：只有 closingValidTo 严格晚于 validFrom 时才切业务时间轴；
            // 相等时（计划态翻转/事后更正）不切，避免 valid_from == valid_to 的空区间。
            if (!closingValidTo.equals(row.getValidTo())) {
                row.splitValidTime(closingValidTo);
            }
            row.supersede(transactionNow);
            return 1;
        }
    }

    @Override
    protected void insertRow(T row) {
        rows.computeIfAbsent(row.getId(), key -> new CopyOnWriteArrayList<>()).add(row);
    }

    private static boolean matches(TemporalEntity row, TemporalQuery query) {
        boolean validHit = !row.getValidFrom().isAfter(query.resolvedAsOf())
                && row.getValidTo().isAfter(query.resolvedAsOf());
        if (!validHit) {
            return false;
        }
        if (query.hasAsKnownAt()) {
            return !row.getTransactionFrom().isAfter(query.asKnownAt())
                    && row.getTransactionTo().isAfter(query.asKnownAt());
        }
        return row.isHot();
    }
}
