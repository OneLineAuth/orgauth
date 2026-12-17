package com.orgauth.test.temporal;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.TemporalQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 时态查询窗口的缺省 / 非法组合测试（冻结包 §8.2）。
 *
 * <p>这几条如果只在 Controller 里实现，4 个服务会有 4 份，必然漂移。
 * 收进值对象后，这里测的就是全项目的唯一实现。
 */
class TemporalQueryTest {

    private static final Instant NOW = Instant.parse("2024-06-15T00:00:00Z");

    @Test
    @DisplayName("都不传 = 当前态")
    void current() {
        TemporalQuery query = TemporalQuery.of(null, null, NOW);
        assertThat(query.hasAsOf()).isFalse();
        assertThat(query.hasAsKnownAt()).isFalse();
        assertThat(query.resolvedAsOf()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("只传 as_known_at 必须 400：无业务意义")
    void knownAtWithoutAsOfRejected() {
        assertThatThrownBy(() -> TemporalQuery.of(null, NOW.minusSeconds(60), NOW))
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(KernelErrorCode.INVALID_TEMPORAL_QUERY.code()));
    }

    @Test
    @DisplayName("as_known_at 晚于 now 必须 400：不能预知未来")
    void knownAtInFutureRejected() {
        assertThatThrownBy(() -> TemporalQuery.of(NOW, NOW.plusSeconds(1), NOW))
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(KernelErrorCode.INVALID_TEMPORAL_QUERY.code()));
    }

    @Test
    @DisplayName("as_known_at < as_of 允许：先发生、后录入是正常场景")
    void knownAtBeforeAsOfAllowed() {
        Instant asOf = Instant.parse("2024-06-01T00:00:00Z");
        Instant knownAt = Instant.parse("2024-06-10T00:00:00Z");
        assertThatCode(() -> TemporalQuery.of(asOf, knownAt, NOW)).doesNotThrowAnyException();
    }
}
