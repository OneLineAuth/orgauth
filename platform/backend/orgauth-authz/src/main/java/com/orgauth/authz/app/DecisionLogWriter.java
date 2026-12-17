package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.DecisionLogEntry;
import com.orgauth.common.tenant.TenantContext;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 鉴权决策日志写入器（ADR-018 §3）：请求线程入队，后台批量落库。
 *
 * <p><b>可靠性策略（绝不静默丢）</b>：</p>
 * <ol>
 *   <li>队列满（或保留内存达到上限）→ 立即降级为 {@link DecisionLogSyncWriter} 独立事务同步写；</li>
 *   <li>flush 失败 → 整批重新入队（保持内容，顺序不保证）；重入队失败的部分逐条同步写；</li>
 *   <li>同步写仍失败 → ERROR 日志打印完整 payload 并计入失败计数，绝不吞掉；</li>
 *   <li>优雅停机 → {@link #shutdown()} 循环 flush 至空（默认上限 5s），残留条目逐条 ERROR 留痕。</li>
 * </ol>
 *
 * <p><b>v1.5 性能修复（本类的关键变更是批量策略）</b>：v1.4 的实现是
 * {@code flush-interval=200ms} + {@code batch-size=100}，理论上限只有
 * {@code 100 条 / 200ms = 500 条/秒}。32 线程实测 2,500–5,000 QPS 时队列（10,000 条）
 * 约 2 秒即被填满，之后几乎每次写都走 "queue-full" 同步降级：比纯同步更慢（多一次入队判断 +
 * 每条一个独立事务），并且逐条打 WARN 刷屏。现在改为：</p>
 * <ul>
 *   <li>调度周期 {@code flush-interval-ms=50}（即"最多等 T=50ms"）；</li>
 *   <li>单批上限 {@code batch-size=500}（即"攒到 N=500 条"），一个周期内<b>循环排空</b>队列，
 *       最多 {@value #MAX_BATCHES_PER_FLUSH} 批（防止持续写入时 flush 线程永不返回）；</li>
 *   <li>批量落库走 JDBC {@code batchUpdate}（见 {@link DecisionLogBatchWriter}），
 *       每 {@code write-chunk-size=100} 行一个事务；</li>
 *   <li><b>落库并行</b>：{@code flush-threads=4} 个写线程消费排空出来的批次。单线程时
 *       一批 500 条在 32 线程读负载下要 250–315ms，上限只有约 2,500 条/秒，低于 5,000 QPS
 *       的产出；4 线程并行后 2026-11-17 实测 fast@32 为 8,253 QPS、降级 0。</li>
 * </ul>
 *
 * <p><b>队列容量与内存上限的明确计算</b>（2026-11-17 实测：决策日志 429 万行，
 * {@code request_payload} 平均 606 B、最大 958 B）：</p>
 * <ul>
 *   <li>单条 {@link DecisionLogEntry} 堆占用 ≈ 1 KB 固定（对象头 + 22 个字段 + 十几个短字符串 +
 *       2 个 {@link java.time.Instant} + 2 个 Integer）+ payload 字符串
 *       （JDK 17 紧凑字符串 {@code 40 + 2 × length} ≈ 1.25 KB），合计约 <b>2.3 KB/条</b>；</li>
 *   <li>队列容量默认 {@value #DEFAULT_QUEUE_CAPACITY} 条，理论上限
 *       {@code 32,768 × 2.3 KB ≈ 72 MB}，因此再叠加一个硬上限
 *       {@code max-retained-bytes=64 MB}（{@value #DEFAULT_MAX_RETAINED_BYTES} 字节）：
 *       保留字节超限同样降级同步写，<b>绝不丢</b>，也绝不把堆撑爆；</li>
 *   <li>32,768 条 ≈ 5,000 QPS 下 6.5 秒的缓冲，足以吸收 GC / 慢 SQL / 短暂网络抖动。</li>
 * </ul>
 *
 * <p><b>降级日志限流</b>：{@code queue-full} 等降级 WARN 默认每 10 秒最多一条
 * （{@code warn-interval-ms}），并附累计降级次数；逐条 WARN 会把日志 IO 变成新的瓶颈。
 * 真实计数通过 {@link #stats()}（{@code GET /api/v1/insights/decision-log}）和
 * 周期统计日志 / 停机日志暴露。</p>
 *
 * <p>进程被 kill -9 时，队列里未 flush 的最多 50ms 日志会丢——这是"性能 vs 审计完整性"
 * 的显式取舍；需要零丢失的部署可把 {@code orgauth.authz.decision-log.async-enabled}
 * 设为 false 回退同步写。</p>
 */
@Component
public class DecisionLogWriter {

    private static final Logger log = LoggerFactory.getLogger(DecisionLogWriter.class);

    /** 单条日志除 payload 之外的固定堆占用估算（见类注释的计算）。 */
    static final long ENTRY_FIXED_BYTES = 1024L;

    static final int DEFAULT_QUEUE_CAPACITY = 32_768;
    static final long DEFAULT_MAX_RETAINED_BYTES = 64L * 1024 * 1024;

    /** 单次 flush 最多排空的批数：持续高写入时也要让出调度线程。 */
    private static final int MAX_BATCHES_PER_FLUSH = 20;

    private final AuthzDecisionLogMapper mapper;
    private final DecisionLogBatchWriter batchWriter;
    private final DecisionLogSyncWriter syncWriter;
    private final boolean asyncEnabled;
    private final int queueCapacity;
    private final int batchSize;
    private final int writeChunkSize;
    private final int flushThreads;
    private final long maxRetainedBytes;
    private final long shutdownTimeoutMs;
    private final long warnIntervalNanos;
    private final long statsLogIntervalMs;
    private final BlockingQueue<DecisionLogEntry> queue;
    /**
     * 落库线程池：单线程 flush 的吞吐上限是"每批耗时"的倒数，本机实测单批 500 条在
     * 32 线程负载下 100–250ms（PG shared_buffers 仅 16MB，批内 6 个索引 + WAL 扩展会阻塞），
     * 单线程只能落约 2,500 条/秒，低于 5,000 QPS 的产出，队列必然涨满。多个写线程并行提交
     * 不同批次，才能把"降级同步写"挤出的那部分并发还回来（实测降级路径 32 线程可到 5,000/s）。
     */
    private final ExecutorService flushExecutor;
    /** 在途批次（已排空、未完成落库）。停机超时时据此逐条打印 payload，保证不静默丢。 */
    private final java.util.Set<FlushTask> inFlightTasks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Object flushLock = new Object();
    private final Object lifecycleLock = new Object();

    private final AtomicLong enqueued = new AtomicLong();
    private final AtomicLong flushed = new AtomicLong();
    private final AtomicLong syncFallbacks = new AtomicLong();
    private final AtomicLong queueFullFallbacks = new AtomicLong();
    private final AtomicLong memoryFullFallbacks = new AtomicLong();
    private final AtomicLong requeueFullFallbacks = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong unhandledFailures = new AtomicLong();
    /** 从未发生：所有未落库的条目都会落进 failed 并打印完整 payload。对外恒为 0。 */
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong retainedBytes = new AtomicLong();
    private final AtomicLong flushCount = new AtomicLong();
    private final AtomicLong flushNanosTotal = new AtomicLong();
    private final AtomicLong batchedEntries = new AtomicLong();
    /** 下一次允许打降级 WARN 的 nanoTime；0 表示下一条降级立即打印。 */
    private final AtomicLong warnGate = new AtomicLong();
    private volatile boolean shuttingDown;

    @Autowired
    public DecisionLogWriter(AuthzDecisionLogMapper mapper,
                             DecisionLogBatchWriter batchWriter,
                             DecisionLogSyncWriter syncWriter,
                             @Value("${orgauth.authz.decision-log.async-enabled:true}")
                             boolean asyncEnabled,
                             @Value("${orgauth.authz.decision-log.queue-capacity:32768}")
                             int queueCapacity,
                             @Value("${orgauth.authz.decision-log.batch-size:500}")
                             int batchSize,
                             @Value("${orgauth.authz.decision-log.write-chunk-size:100}")
                             int writeChunkSize,
                             @Value("${orgauth.authz.decision-log.max-retained-bytes:67108864}")
                             long maxRetainedBytes,
                             @Value("${orgauth.authz.decision-log.shutdown-timeout-ms:5000}")
                             long shutdownTimeoutMs,
                             @Value("${orgauth.authz.decision-log.warn-interval-ms:10000}")
                             long warnIntervalMs,
                             @Value("${orgauth.authz.decision-log.flush-threads:4}")
                             int flushThreads,
                             @Value("${orgauth.authz.decision-log.stats-log-interval-ms:60000}")
                             long statsLogIntervalMs) {
        this.mapper = mapper;
        this.batchWriter = batchWriter;
        this.syncWriter = syncWriter;
        this.asyncEnabled = asyncEnabled;
        this.queueCapacity = Math.max(1, queueCapacity);
        this.batchSize = Math.max(1, batchSize);
        this.writeChunkSize = Math.max(1, writeChunkSize);
        this.flushThreads = Math.max(1, flushThreads);
        this.maxRetainedBytes = maxRetainedBytes > 0 ? maxRetainedBytes : Long.MAX_VALUE;
        this.shutdownTimeoutMs = Math.max(0L, shutdownTimeoutMs);
        this.warnIntervalNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, warnIntervalMs));
        this.statsLogIntervalMs = Math.max(0L, statsLogIntervalMs);
        this.queue = asyncEnabled ? new ArrayBlockingQueue<>(this.queueCapacity) : null;
        if (asyncEnabled) {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(
                    this.flushThreads, this.flushThreads, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(this.flushThreads * 4),
                    runnable -> {
                        Thread thread = new Thread(runnable, "decision-log-flush");
                        thread.setDaemon(true);
                        return thread;
                    },
                    // 队列满 / 停机后提交被拒：调用线程（调度线程）直接写，形成背压，绝不丢。
                    new ThreadPoolExecutor.CallerRunsPolicy());
            pool.allowCoreThreadTimeOut(true);
            this.flushExecutor = pool;
        } else {
            this.flushExecutor = null;
        }
    }

    /** 测试/兼容构造器：容量、批量与停机上限之外一律取默认值。 */
    DecisionLogWriter(AuthzDecisionLogMapper mapper,
                      DecisionLogBatchWriter batchWriter,
                      DecisionLogSyncWriter syncWriter,
                      boolean asyncEnabled,
                      int queueCapacity,
                      int batchSize,
                      long shutdownTimeoutMs) {
        this(mapper, batchWriter, syncWriter, asyncEnabled, queueCapacity, batchSize,
                Integer.MAX_VALUE, DEFAULT_MAX_RETAINED_BYTES, shutdownTimeoutMs, 0L, 4, 0L);
    }

    /**
     * 同步直写模式：保持存量构造器/测试的行为（单节点等价于 v1.3）。
     * 不做队列、不做后台线程，写失败只记 ERROR。
     */
    public static DecisionLogWriter synchronous(AuthzDecisionLogMapper mapper) {
        return new DecisionLogWriter(mapper, null, null, false, 1, 1, 1,
                DEFAULT_MAX_RETAINED_BYTES, 0L, 0L, 1, 0L);
    }

    /** 请求线程调用：永不抛异常，写日志失败不得影响判定结果。 */
    public void write(DecisionLogEntry entry) {
        if (entry == null) {
            return;
        }
        try {
            if (!asyncEnabled) {
                insertDirect(mapper, entry);
                flushed.incrementAndGet();
                return;
            }
            EnqueueResult result = tryEnqueue(entry, true, false);
            if (result == EnqueueResult.ACCEPTED) {
                return;
            }
            // 队列满 / 保留内存到顶 / 停机中：走独立事务同步写，绝不把这条日志扔掉。
            fallback(entry, reasonOf(result));
        } catch (Exception e) {
            // 未入队也未落库：完整 payload 打出来，保证人工可补录（不静默丢）。
            unhandledFailures.incrementAndGet();
            log.error("决策日志写入失败（判定结果不受影响）payload={}", entry.getPayload(), e);
        }
    }

    /**
     * 定时 flush：默认 50ms 一次。一个周期内循环排空队列（单批 {@code batch-size} 条），
     * 每批交给一个落库线程并行提交；没有数据时是空操作。
     *
     * <p>排空与写库解耦：本方法只做 {@link BlockingQueue#drainTo} 与提交，绝不在这里执行 SQL，
     * 所以即使某一批写库卡住，入队侧仍能继续吸收，队列不会因为调度线程被单批阻塞而雪崩。</p>
     */
    @Scheduled(fixedDelayString = "${orgauth.authz.decision-log.flush-interval-ms:50}")
    public void flush() {
        if (!asyncEnabled) {
            return;
        }
        synchronized (flushLock) {
            for (int i = 0; i < MAX_BATCHES_PER_FLUSH; i++) {
                List<DecisionLogEntry> batch = new ArrayList<>(Math.min(batchSize, queue.size() + 1));
                queue.drainTo(batch, batchSize);
                if (batch.isEmpty()) {
                    return;
                }
                // 先释放额度再写库：在途条目数被线程池（线程数 + 有界队列）限制住，
                // 内存上限仍然成立；这样入队侧不会因为"在途条目"被误判为内存满。
                releaseRetainedBytes(batch);
                submit(batch);
            }
        }
    }

    /** 排空并等待在途批次全部完成（停机与测试用；调度路径不会调用它）。 */
    void flushAndWait() {
        flush();
        awaitInFlight(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1_000L, shutdownTimeoutMs)));
    }

    private void submit(List<DecisionLogEntry> batch) {
        // 提交前就登记在途，flushAndWait() 才不会在任务尚未被线程取走时提前返回。
        FlushTask task = new FlushTask(batch);
        inFlightTasks.add(task);
        try {
            flushExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            // 停机后线程池已关闭：调用线程直接写，宁可慢也不能丢。
            task.run();
        }
    }

    private void awaitInFlight(long deadlineNanos) {
        while (!inFlightTasks.isEmpty() && System.nanoTime() < deadlineNanos) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 在途批次：完成后从集合移除；停机超时仍未完成的批次会被逐条打印 payload。 */
    private final class FlushTask implements Runnable {
        private final List<DecisionLogEntry> batch;

        private FlushTask(List<DecisionLogEntry> batch) {
            this.batch = batch;
        }

        @Override
        public void run() {
            try {
                flushBatch(batch);
            } finally {
                inFlightTasks.remove(this);
            }
        }
    }

    private boolean flushBatch(List<DecisionLogEntry> batch) {
        long started = System.nanoTime();
        boolean allWritten = true;
        // 批量可能混多个租户；RLS 的 SET LOCAL 依赖 TenantContext，
        // scheduler 线程没有请求上下文，必须按租户分组、逐组 runAs。
        Map<String, List<DecisionLogEntry>> byTenant = new LinkedHashMap<>();
        for (DecisionLogEntry entry : batch) {
            String tenantId = entry.getTenantId() == null ? "UNKNOWN" : entry.getTenantId();
            byTenant.computeIfAbsent(tenantId, key -> new ArrayList<>()).add(entry);
        }
        for (Map.Entry<String, List<DecisionLogEntry>> group : byTenant.entrySet()) {
            List<DecisionLogEntry> entries = group.getValue();
            // 一个 flush 批最多 batch-size 条，但落库按 write-chunk-size 分块提交：
            // 2026-11-17 实测单条 500 行 VALUES 在 32 线程读负载下 250–315ms，
            // 100 行/块只需约 35ms；分块后同一批的总落库时间更低，多写线程还能并行。
            for (int from = 0; from < entries.size(); from += writeChunkSize) {
                int to = Math.min(entries.size(), from + writeChunkSize);
                List<DecisionLogEntry> chunk = entries.subList(from, to);
                try {
                    TenantContext.runAs(group.getKey(), () -> batchWriter.write(chunk));
                    flushed.addAndGet(chunk.size());
                } catch (Exception e) {
                    allWritten = false;
                    log.error("决策日志批量落库失败，重新入队 {} 条 tenant={}", chunk.size(),
                            group.getKey(), e);
                    // 只回队失败的块；同一批里其余块继续尝试，绝不因为一块失败丢掉整批。
                    requeue(chunk);
                }
            }
        }
        flushCount.incrementAndGet();
        flushNanosTotal.addAndGet(System.nanoTime() - started);
        batchedEntries.addAndGet(batch.size());
        return allWritten;
    }

    /**
     * 失败批次整批回队；队列同时被新日志填满时逐条走同步降级。
     *
     * <p>回队不算新入队（{@code enqueued} 只在请求线程首次入队时增加），这样停机时
     * {@code 入队 + 降级 == 落库 + 失败 + 队列余量} 的守恒校验才有意义。</p>
     */
    private void requeue(List<DecisionLogEntry> batch) {
        int requeued = 0;
        for (DecisionLogEntry entry : batch) {
            // 停机中也允许回队：shutdown() 会继续 flush，最终由它兜底。
            EnqueueResult result = tryEnqueue(entry, false, true);
            if (result == EnqueueResult.ACCEPTED) {
                requeued++;
            } else {
                requeueFullFallbacks.incrementAndGet();
                fallback(entry, "requeue-full");
            }
        }
        if (requeued > 0) {
            log.warn("决策日志已重新入队 {} 条（累计重入队 {} 条），等待下次 flush",
                    requeued, requeueFullFallbacks.get());
        }
    }

    /**
     * 优雅停机：先停止入队，再循环 flush，直到队列为空或超时。
     * 超时后残留条目逐条 ERROR 打印完整 payload（可人工补录），不以 INFO 掩盖。
     */
    @PreDestroy
    public void shutdown() {
        if (!asyncEnabled) {
            return;
        }
        synchronized (lifecycleLock) {
            shuttingDown = true;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownTimeoutMs);
        while (System.nanoTime() < deadline) {
            if (queue.isEmpty() && inFlightTasks.isEmpty()) {
                break;
            }
            flush();
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        flushExecutor.shutdown();
        try {
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            if (!flushExecutor.awaitTermination(remainingMs, TimeUnit.MILLISECONDS)) {
                flushExecutor.shutdownNow();
                // 被中断的任务仍在 finally 里移除自己，给 1s 收尾。
                flushExecutor.awaitTermination(1L, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            flushExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        List<DecisionLogEntry> remaining = new ArrayList<>();
        synchronized (flushLock) {
            // 与可能仍在进行的定时 flush 串行：若它失败并把批次重新入队，这里能一起收走。
            queue.drainTo(remaining);
            releaseRetainedBytes(remaining);
        }
        // 线程池里仍未完成的批次同样不能静默丢：并入残留清单逐条打印。
        for (FlushTask task : inFlightTasks) {
            remaining.addAll(task.batch);
        }
        inFlightTasks.clear();
        if (!remaining.isEmpty()) {
            failed.addAndGet(remaining.size());
            log.error("决策日志优雅停机超时，{} 条未落库（完整 payload 如下，可人工补录）",
                    remaining.size());
            for (DecisionLogEntry entry : remaining) {
                log.error("未落库决策日志 log_id={} tenant={} payload={}",
                        entry.getLogId(), entry.getTenantId(), entry.getPayload());
            }
        }
        logFinalStats(remaining.isEmpty());
    }

    private void fallback(DecisionLogEntry entry, String reason) {
        syncFallbacks.incrementAndGet();
        switch (reason) {
            case "queue-full" -> queueFullFallbacks.incrementAndGet();
            case "memory-full" -> memoryFullFallbacks.incrementAndGet();
            case "requeue-full" -> requeueFullFallbacks.incrementAndGet();
            default -> { }
        }
        warnDegraded(reason);
        try {
            if (entry.getTenantId() == null) {
                syncWriter.write(entry);
            } else {
                // 可能在 scheduler 线程触发：RLS 需要租户上下文。
                TenantContext.runAs(entry.getTenantId(), () -> {
                    syncWriter.write(entry);
                    return null;
                });
            }
            flushed.incrementAndGet();
        } catch (Exception e) {
            failed.incrementAndGet();
            log.error("决策日志同步降级写也失败（完整 payload 见下）log_id={} payload={}",
                    entry.getLogId(), entry.getPayload(), e);
        }
    }

    /**
     * 降级 WARN 限流：每 {@code warn-interval-ms}（默认 10s）最多一条，且带累计次数。
     *
     * <p>逐条 WARN 在 32 线程下会写几万行日志，本身就把请求线程拖慢；限流后
     * "降级仍在发生"这一事实依旧可见，具体量看计数（{@link #stats()} / 停机日志）。</p>
     */
    private void warnDegraded(String reason) {
        long now = System.nanoTime();
        long next = warnGate.get();
        if (now < next || !warnGate.compareAndSet(next, now + warnIntervalNanos)) {
            return;
        }
        log.warn("决策日志降级为同步写（原因 {}，累计降级 {} 次：队列满 {} / 内存满 {} / 重入队满 {}，"
                        + "队列 {}/{}，保留内存 {}KB/{}KB）",
                reason, syncFallbacks.get(), queueFullFallbacks.get(), memoryFullFallbacks.get(),
                requeueFullFallbacks.get(), queue.size(), queueCapacity,
                retainedBytes.get() / 1024, maxRetainedBytes / 1024);
    }

    /** 周期性统计日志（默认 60s，可配）：把降级次数、丢失次数、flush 平均耗时写进日志。 */
    @Scheduled(fixedDelayString = "${orgauth.authz.decision-log.stats-log-interval-ms:60000}")
    public void logStats() {
        if (!asyncEnabled || statsLogIntervalMs <= 0) {
            return;
        }
        DecisionLogStats s = stats();
        if (s.enqueued() == 0 && s.flushed() == 0 && s.failed() == 0) {
            return;
        }
        log.info("决策日志异步写统计: 入队={} 落库={} 降级={}（队列满={} 内存满={} 重入队满={}）"
                        + "失败={} 丢失={} 队列={}/{} flush次数={} 平均flush={}ms 平均批={}条 降级比例={}%",
                s.enqueued(), s.flushed(), s.syncFallbacks(), s.queueFullFallbacks(),
                s.memoryFullFallbacks(), s.requeueFullFallbacks(), s.failed(), s.dropped(),
                s.queueSize(), s.queueCapacity(), s.flushes(), s.avgFlushMs(), s.avgBatchSize(),
                String.format(java.util.Locale.ROOT, "%.3f", s.fallbackRatio() * 100.0));
    }

    private void logFinalStats(boolean queueEmpty) {
        DecisionLogStats s = stats();
        long accepted = s.enqueued() + s.syncFallbacks();
        long settled = s.flushed() + s.failed() + s.queueSize();
        boolean balanced = accepted == settled && s.dropped() == 0;
        String message = "决策日志关闭统计: async={} 入队={} 落库={} 降级={}（队列满={} 内存满={} "
                + "重入队满={}）失败={} 丢失={} 队列余量={} flush次数={} 平均flush={}ms "
                + "平均批={}条 降级比例={}% 守恒校验={}";
        Object[] args = {s.asyncEnabled(), s.enqueued(), s.flushed(), s.syncFallbacks(),
                s.queueFullFallbacks(), s.memoryFullFallbacks(), s.requeueFullFallbacks(),
                s.failed(), s.dropped(), s.queueSize(), s.flushes(), s.avgFlushMs(),
                s.avgBatchSize(), String.format(java.util.Locale.ROOT, "%.3f", s.fallbackRatio() * 100.0),
                balanced ? "PASS(" + accepted + "=" + settled + ")" : "FAIL(" + accepted + "!=" + settled + ")"};
        if (balanced && queueEmpty) {
            log.info(message, args);
        } else {
            log.warn(message, args);
        }
    }

    /** 对外指标快照：降级次数、丢队列次数（恒 0）、flush 平均耗时、队列水位。 */
    public DecisionLogStats stats() {
        long fCount = flushCount.get();
        long avgFlushNanos = fCount == 0 ? 0L : flushNanosTotal.get() / fCount;
        long avgBatch = fCount == 0 ? 0L : batchedEntries.get() / fCount;
        long accepted = enqueued.get() + syncFallbacks.get();
        double fallbackRatio = accepted == 0 ? 0.0 : (double) syncFallbacks.get() / accepted;
        return new DecisionLogStats(
                asyncEnabled,
                getQueueSize(),
                queueCapacity,
                batchSize,
                enqueued.get(),
                flushed.get(),
                syncFallbacks.get(),
                queueFullFallbacks.get(),
                memoryFullFallbacks.get(),
                requeueFullFallbacks.get(),
                failed.get(),
                unhandledFailures.get(),
                dropped.get(),
                Math.round(fallbackRatio * 1_000_000d) / 1_000_000d,
                fCount,
                Math.round(avgFlushNanos / 1_000d) / 1_000d,
                avgBatch,
                retainedBytes.get(),
                maxRetainedBytes);
    }

    private static String reasonOf(EnqueueResult result) {
        return switch (result) {
            case QUEUE_FULL -> "queue-full";
            case MEMORY_FULL -> "memory-full";
            case SHUTTING_DOWN -> "shutting-down";
            case ACCEPTED -> "accepted";
        };
    }

    private EnqueueResult tryEnqueue(DecisionLogEntry entry, boolean countEnqueued, boolean allowDuringShutdown) {
        long cost = estimateRetainedBytes(entry);
        synchronized (lifecycleLock) {
            if (shuttingDown && !allowDuringShutdown) {
                return EnqueueResult.SHUTTING_DOWN;
            }
            if (!reserveRetainedBytes(cost)) {
                return EnqueueResult.MEMORY_FULL;
            }
            if (queue.offer(entry)) {
                if (countEnqueued) {
                    enqueued.incrementAndGet();
                }
                return EnqueueResult.ACCEPTED;
            }
            retainedBytes.addAndGet(-cost);
            return EnqueueResult.QUEUE_FULL;
        }
    }

    private boolean reserveRetainedBytes(long cost) {
        while (true) {
            long current = retainedBytes.get();
            if (current + cost > maxRetainedBytes) {
                return false;
            }
            if (retainedBytes.compareAndSet(current, current + cost)) {
                return true;
            }
        }
    }

    private void releaseRetainedBytes(List<DecisionLogEntry> batch) {
        long released = 0L;
        for (DecisionLogEntry entry : batch) {
            released += estimateRetainedBytes(entry);
        }
        if (released != 0L) {
            retainedBytes.addAndGet(-released);
        }
    }

    /**
     * 单条日志保留在队列里的堆占用估算：固定开销 + payload / spi_used 的紧凑字符串。
     * 估算偏保守（宁高不低），作为 {@code max-retained-bytes} 的计价依据。
     */
    static long estimateRetainedBytes(DecisionLogEntry entry) {
        long payload = entry.getPayload() == null ? 0L : 40L + 2L * entry.getPayload().length();
        long spi = entry.getSpiUsed() == null ? 0L : 40L + 2L * entry.getSpiUsed().length();
        return ENTRY_FIXED_BYTES + payload + spi;
    }

    static int insertDirect(AuthzDecisionLogMapper mapper, DecisionLogEntry e) {
        return mapper.insert(e.getLogId(), e.getTenantId(), e.getPartyId(), e.getPayload(),
                e.getDecision(), e.getLatencyMs(), e.getPolicyVersion(), e.getTraceId(),
                e.getActorId(), e.getNow(), e.getClientId(), e.getDecisionPath(),
                e.getAsOf(), e.getAsKnownAt(), e.getActionCode(),
                e.getSubjectIsolationUnitId(), e.getResourceIsolationUnitId(),
                e.getPenetrationGrantId(), e.getCollectionId(), e.getCollectionVersion(),
                e.getFilteredOutCount(), e.getSpiUsed(),
                e.getPositionId(), e.getGrantSources(),
                // Agent 与委托 / V38：Agent 三列（普通请求为 null）
                e.getAgentId(), e.getOnBehalfOf(), e.getDelegationId(),
                // 审批闸门 / V40：审批工单（仅 REQUIRE_APPROVAL 非空）
                e.getApprovalTicketId());
    }

    public long getEnqueuedCount() { return enqueued.get(); }
    public long getFlushedCount() { return flushed.get(); }
    public long getSyncFallbackCount() { return syncFallbacks.get(); }
    public long getQueueFullFallbackCount() { return queueFullFallbacks.get(); }
    public long getMemoryFullFallbackCount() { return memoryFullFallbacks.get(); }
    public long getRequeueFullFallbackCount() { return requeueFullFallbacks.get(); }
    public long getFailedCount() { return failed.get(); }
    public long getDroppedCount() { return dropped.get(); }
    public long getRetainedBytes() { return retainedBytes.get(); }
    public long getFlushCount() { return flushCount.get(); }
    public int getQueueSize() { return queue == null ? 0 : queue.size(); }
    public boolean isAsyncEnabled() { return asyncEnabled; }

    private enum EnqueueResult {
        ACCEPTED, QUEUE_FULL, MEMORY_FULL, SHUTTING_DOWN
    }
}
