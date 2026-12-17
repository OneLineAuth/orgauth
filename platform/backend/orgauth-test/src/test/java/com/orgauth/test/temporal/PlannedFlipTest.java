package com.orgauth.test.temporal;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.temporal.RecordStatus;
import com.orgauth.common.temporal.TemporalColumnPolicy;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.temporal.WriteActor;
import com.orgauth.common.temporal.WriteActorContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.test.support.InMemoryTemporalRepository;
import com.orgauth.test.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归防线 2：计划态翻转（评审 F3-2）。
 *
 * <p>协议（架构 §5.1）：{@code PLANNED} 由定时 Job 扫到生效日后翻成 {@code ACTIVE}；
 * 翻转事务内必须先闭合旧行（record_status='SUPERSEDED'、transaction_to=now），再插入新行。
 *
 * <p>为什么这条最容易写错：新行与旧行的 {@code valid_from} 相同。若像普通变更那样
 * 把旧行的 valid_to 设成"生效日"，就得到 {@code valid_from == valid_to} 的空区间：
 * 约束会被触发（插入失败，Job 每天失败一次），或者约束缺失时产生一条永远查不到的幽灵行。
 *
 * <p>断言包含冻结包 §8.3 的 A3：翻转后<b>任一时点</b> count(*)=1，
 * 包括生效前（0 条，因为还没生效）、生效当天、生效后。
 */
class PlannedFlipTest {

    private static final Instant NOW = Instant.parse("2024-06-15T00:00:00Z");
    private static final Instant EFFECTIVE = Instant.parse("2024-06-20T00:00:00Z");

    private MutableClock clock;
    private InMemoryTemporalRepository<SampleEntity> repository;

    @BeforeEach
    void setUp() {
        TenantContext.set("T001");
        clock = new MutableClock(NOW);
        TemporalWriteGuard guard = new TemporalWriteGuard(TemporalColumnPolicy.of(Map.of(
                "org_unit", new TemporalColumnPolicy.TableRule(
                        List.of("tenant_id", "org_unit_id", "org_code"),
                        List.of("lifecycle_status")))));
        repository = new InMemoryTemporalRepository<>("org_unit", guard, new ClockProvider(clock));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        WriteActorContext.clear();
    }

    @Test
    @DisplayName("PLANNED → ACTIVE：旧行 SUPERSEDED 且 tx 闭合，新行 ACTIVE，任一时点 count(*)=1")
    void plannedRowFlipsToActive() {
        // 1) 提前录入一个 6/20 生效的组织：此刻应落为 PLANNED
        SampleEntity planned = repository.insert(
                SampleEntity.create("1", "OU-A", "研发一部"), EFFECTIVE);
        assertThat(planned.getRecordStatus()).isEqualTo(RecordStatus.PLANNED);
        assertThat(planned.getTransactionFrom()).isEqualTo(NOW);

        // 2) 时间推进到生效日，翻转 Job 以 SYSTEM_JOB 身份执行（业务 API 不得改 record_status）
        clock.setInstant(EFFECTIVE);
        WriteActorContext.runAs(WriteActor.SYSTEM_JOB, () -> {
            repository.closeAndInsert(planned.withName("研发一部"), EFFECTIVE);
        });

        List<SampleEntity> rows = repository.versionsOf("1");
        assertThat(rows).hasSize(2);

        SampleEntity old = rows.get(0);
        assertThat(old.getRecordStatus()).isEqualTo(RecordStatus.SUPERSEDED);
        assertThat(old.isHot()).isFalse();
        assertThat(old.getTransactionTo()).isEqualTo(EFFECTIVE);
        // 翻转不切业务时间轴：旧行 valid 区间保持不变（否则就是空区间）
        assertThat(old.getValidFrom()).isEqualTo(EFFECTIVE);
        assertThat(old.getValidTo()).isEqualTo(TemporalConstants.INFINITY);

        SampleEntity active = rows.get(1);
        assertThat(active.getRecordStatus()).isEqualTo(RecordStatus.ACTIVE);
        assertThat(active.isHot()).isTrue();
        assertThat(active.getValidFrom()).isEqualTo(EFFECTIVE);
        assertThat(active.getTransactionFrom()).isEqualTo(EFFECTIVE);
        assertThat(active.getVersionNo()).isEqualTo(2);
        assertThat(active.getValidFrom()).isBefore(active.getValidTo());

        // 3) A3 断言：任一时点当前行恰好 1 条；生效前为 0（计划态不算"生效"）
        assertThat(repository.countHotAt("1", NOW)).isZero();
        assertThat(repository.countHotAt("1", EFFECTIVE)).isEqualTo(1);
        assertThat(repository.countHotAt("1", EFFECTIVE.plusSeconds(86_400))).isEqualTo(1);
    }
}
