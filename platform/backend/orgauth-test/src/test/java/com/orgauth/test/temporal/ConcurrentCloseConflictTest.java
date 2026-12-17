package com.orgauth.test.temporal;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.temporal.TemporalColumnPolicy;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.test.support.InMemoryTemporalRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归防线 3：CAS 并发闭合冲突（评审 F3-3）。
 *
 * <p>场景：两个请求同时改同一个部门，都读到了 version_no=1 的热行。
 * 预期：<b>恰好一个成功，另一个拿到 409</b>；不允许出现
 * ① 两个都成功（产生两条 version=2 的热行 → as_of 查询同时命中两条当前行）；
 * ② 第二个拿到 500（前端无法重试，且会把并发冲突当成系统故障）；
 * ③ 第二个静默成功（业务以为改了两处，实际丢了一次）。
 *
 * <p>为什么用内存仓储而不是真库：
 * 真库上要稳定复现"两线程都读到 v1 之后才有一个闭合"，需要靠 sleep 或锁，测试极易 flaky。
 * 这里用 {@link CyclicBarrier} 把两个线程精确卡在"已读完、未闭合"的位置，
 * 让竞态成为确定性事件。真库那层测的是"DB 是否真的按 CAS 语义影响 0 行"（G3 集成测试）。
 *
 * <p>断言的关键是错误码与 HTTP 状态：{@code TS-COM-2001} / 409。
 * 若内核某天把"影响 0 行"翻译成 RuntimeException，这条会立刻失败。
 */
class ConcurrentCloseConflictTest {

    private static final Instant VALID_FROM = Instant.parse("2024-06-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2024-06-15T00:00:00Z");
    private static final Instant EFFECTIVE = Instant.parse("2024-06-20T00:00:00Z");

    private InMemoryTemporalRepository<SampleEntity> repository;
    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        TenantContext.set("T001");
        TemporalWriteGuard guard = new TemporalWriteGuard(TemporalColumnPolicy.of(Map.of(
                "org_unit", new TemporalColumnPolicy.TableRule(
                        List.of("tenant_id", "org_unit_id", "org_code"),
                        List.of("lifecycle_status")))));
        repository = new InMemoryTemporalRepository<>("org_unit", guard, ClockProvider.fixed(NOW));
        repository.insert(SampleEntity.create("1", "OU-A", "研发一部"), VALID_FROM);
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        TenantContext.clear();
    }

    @Test
    @DisplayName("两个线程以同一 version_no 闭合：一个成功、一个 409（不是 500，也不是静默成功）")
    void concurrentCloseYieldsExactlyOneWinner() throws Exception {
        // 两个候选都基于同一份"当前行"产生 —— 这正是真实并发里两个请求各自读到 v1 的情形
        SampleEntity candidateA = SampleEntity.create("1", "OU-A", "研发一部").withName("研发一部-A");
        SampleEntity candidateB = SampleEntity.create("1", "OU-A", "研发一部").withName("研发一部-B");

        CyclicBarrier bothLoaded = new CyclicBarrier(2);
        repository.setBeforeCloseHook(() -> {
            try {
                // 卡在"已 loadOne、未 CAS"的位置：确保两个线程都读到 v1 之后才有人闭合
                bothLoaded.await(3, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new IllegalStateException("并发测试同步失败", ex);
            }
        });

        CountDownLatch start = new CountDownLatch(1);
        List<Future<SampleEntity>> futures = new ArrayList<>();
        for (SampleEntity candidate : List.of(candidateA, candidateB)) {
            Callable<SampleEntity> task = () -> {
                start.await(3, TimeUnit.SECONDS);
                return repository.closeAndInsert(candidate, EFFECTIVE);
            };
            futures.add(pool.submit(task));
        }
        start.countDown();

        AtomicInteger succeeded = new AtomicInteger();
        List<Throwable> failures = new ArrayList<>();
        for (Future<SampleEntity> future : futures) {
            try {
                future.get(5, TimeUnit.SECONDS);
                succeeded.incrementAndGet();
            } catch (java.util.concurrent.ExecutionException ex) {
                failures.add(ex.getCause());
            }
        }

        // 1) 恰好一个成功
        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(failures).hasSize(1);

        // 2) 失败方拿到的是 409 业务冲突，而不是 500 / 静默成功
        Throwable failure = failures.get(0);
        assertThat(failure).isInstanceOf(BizException.class);
        BizException conflict = (BizException) failure;
        assertThat(conflict.getCode()).isEqualTo(KernelErrorCode.TEMPORAL_CONFLICT.code());
        assertThat(conflict.getHttpStatus()).isEqualTo(409);

        // 3) 数据侧：只有两条版本行，且只有一条热行（没有产生两条 v2）
        assertThat(repository.versionsOf("1")).hasSize(2);
        assertThat(repository.countHotAt("1", EFFECTIVE)).isEqualTo(1);
    }
}
