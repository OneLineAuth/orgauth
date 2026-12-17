package com.orgauth.test.temporal;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.temporal.RecordStatus;
import com.orgauth.common.temporal.TemporalColumnPolicy;
import com.orgauth.common.temporal.TemporalConstants;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.test.support.InMemoryTemporalRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归防线 1：认识时间纠正（评审 F3-1）。
 *
 * <p>场景：同一实体，{@code effectiveFrom == current.validFrom}（例如把 6/1 生效的错误名称在 6/15 更正，
 * 业务生效时间仍是 6/1）。
 *
 * <p>正确行为：只闭合旧行的 {@code transaction_to}，{@code valid_to} <b>保持不变</b>；
 * 新行的 valid 区间与旧行完全相同。这样：
 * <ul>
 *   <li>{@code as_known_at=6/10} 查不到更正后的名称（那时我们还不知道）；</li>
 *   <li>{@code as_known_at=6/20} 查得到；</li>
 *   <li>不会出现 {@code valid_from == valid_to} 的空区间（否则违反 ck_valid_range）。</li>
 * </ul>
 *
 * <p>错误行为（本测试要拦住的）：按 effectiveFrom 切分 valid 轴 → 旧行 valid_to = 6/1 = valid_from，
 * 插入时直接被 ck_valid_range 拒绝，或者（更糟）约束没生效时产生一条永远不可见的幽灵行。
 * 这是双时态实现里最常见的 off-by-one，且只在"同一天更正"的 case 下出现，手工测试几乎测不到。
 */
class RealTimeCorrectionTest {

    private static final Instant VALID_FROM = Instant.parse("2024-06-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2024-06-15T00:00:00Z");

    private InMemoryTemporalRepository<SampleEntity> repository;

    @BeforeEach
    void setUp() {
        TenantContext.set("T001");
        TemporalWriteGuard guard = new TemporalWriteGuard(TemporalColumnPolicy.of(Map.of(
                "org_unit", new TemporalColumnPolicy.TableRule(
                        List.of("tenant_id", "org_unit_id", "org_code"),
                        List.of("lifecycle_status")))));
        repository = new InMemoryTemporalRepository<>("org_unit", guard, ClockProvider.fixed(NOW));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("effectiveFrom == current.validFrom：只闭合 tx 轴，valid 区间原样保留，不触发 ck_valid_range")
    void correctionKeepsValidRangeUntouched() {
        SampleEntity v1 = repository.insert(SampleEntity.create("1", "OU-A", "研发一部"), VALID_FROM);

        // 同一业务生效时点做认识时间纠正：这是"更正"，不是"业务时间切分"
        SampleEntity v2 = repository.closeAndInsert(v1.withName("研发一部（更正）"), VALID_FROM);

        List<SampleEntity> rows = repository.versionsOf("1");
        assertThat(rows).hasSize(2);

        SampleEntity old = rows.get(0);
        // 旧行：认识时间轴闭合
        assertThat(old.isHot()).isFalse();
        assertThat(old.getRecordStatus()).isEqualTo(RecordStatus.SUPERSEDED);
        assertThat(old.getTransactionTo()).isEqualTo(NOW);
        // 关键断言：业务时间轴没有被切分（否则就是空区间）
        assertThat(old.getValidFrom()).isEqualTo(VALID_FROM);
        assertThat(old.getValidTo()).isEqualTo(TemporalConstants.INFINITY);
        assertThat(old.getValidFrom()).isBefore(old.getValidTo());

        // 新行：valid 区间与旧行完全一致，认识时间轴从 NOW 开始
        assertThat(v2.getValidFrom()).isEqualTo(VALID_FROM);
        assertThat(v2.getValidTo()).isEqualTo(TemporalConstants.INFINITY);
        assertThat(v2.getTransactionFrom()).isEqualTo(NOW);
        assertThat(v2.getRecordStatus()).isEqualTo(RecordStatus.ACTIVE);
        assertThat(v2.getVersionNo()).isEqualTo(2);

        // 任一时点只命中一条当前行
        assertThat(repository.countHotAt("1", Instant.parse("2024-06-10T00:00:00Z"))).isEqualTo(1);
        assertThat(repository.countHotAt("1", NOW)).isEqualTo(1);
    }
}
