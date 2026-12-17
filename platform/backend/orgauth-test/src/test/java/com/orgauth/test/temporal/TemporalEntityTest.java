package com.orgauth.test.temporal;

import com.orgauth.common.temporal.RecordStatus;
import com.orgauth.common.temporal.TemporalEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 时态实体基础行为测试：闭开区间、闭合只能一次、valid 轴不能切出空区间。
 *
 * <p>这三条是"时态写入内核"能不能被信任的最小集合。它们不依赖数据库，
 * 因此可以在每次提交时高速运行（CI G1 的 domain 覆盖率要求靠这类测试支撑）。
 */
class TemporalEntityTest {

    private static final Instant FROM = Instant.parse("2024-06-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2024-06-15T00:00:00Z");

    private static SampleEntity newStampedEntity() {
        SampleEntity entity = new SampleEntity();
        entity.setId("1");
        entity.setTenantId("T001");
        entity.stampAsNewVersion(FROM, NOW, RecordStatus.ACTIVE);
        return entity;
    }

    @Test
    @DisplayName("闭开区间：from 命中、to 不命中")
    void halfOpenInterval() {
        SampleEntity entity = newStampedEntity();
        entity.setValidTo(Instant.parse("2024-07-01T00:00:00Z"));

        assertThat(entity.isValidAt(FROM)).isTrue();
        assertThat(entity.isValidAt(FROM.plusSeconds(1))).isTrue();
        assertThat(entity.isValidAt(entity.getValidTo())).isFalse();
        assertThat(entity.isValidAt(entity.getValidTo().plusSeconds(1))).isFalse();
    }

    @Test
    @DisplayName("新版本行的时态字段由系统塑造，且 tx 轴从当前时刻开始")
    void stampNewVersion() {
        SampleEntity entity = newStampedEntity();
        assertThat(entity.getValidFrom()).isEqualTo(FROM);
        assertThat(entity.getTransactionFrom()).isEqualTo(NOW);
        assertThat(entity.getRecordStatus()).isEqualTo(RecordStatus.ACTIVE);
        assertThat(entity.isHot()).isTrue();
    }

    @Test
    @DisplayName("迟到的未来版本 = PLANNED（由系统按生效时点推导）")
    void futureVersionIsPlanned() {
        Instant future = NOW.plusSeconds(3600);
        SampleEntity entity = new SampleEntity();
        entity.stampAsNewVersion(future, NOW, RecordStatus.resolve(future, NOW));
        assertThat(entity.getRecordStatus()).isEqualTo(RecordStatus.PLANNED);
        assertThat(RecordStatus.resolve(FROM, NOW)).isEqualTo(RecordStatus.ACTIVE);
    }

    @Test
    @DisplayName("同一行不能闭合两次（应用层第一道闸）")
    void cannotSupersedeTwice() {
        SampleEntity entity = newStampedEntity();
        entity.supersede(NOW.plusSeconds(10));
        assertThat(entity.isHot()).isFalse();
        assertThat(entity.getRecordStatus()).isEqualTo(RecordStatus.SUPERSEDED);

        assertThatThrownBy(() -> entity.supersede(NOW.plusSeconds(20)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已被闭合");
    }

    @Test
    @DisplayName("valid 轴不能切成空区间（ck_valid_range 的应用层前置校验）")
    void cannotSplitToEmptyRange() {
        SampleEntity entity = newStampedEntity();
        assertThatThrownBy(() -> entity.splitValidTime(FROM))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid_to 必须晚于 valid_from");
    }

    /** 最小具体实体：只为测试内核，不承载业务字段。 */
    private static final class SampleEntity extends TemporalEntity {
        @Override
        public Map<String, Object> columnSnapshot() {
            return super.columnSnapshot();
        }
    }
}
