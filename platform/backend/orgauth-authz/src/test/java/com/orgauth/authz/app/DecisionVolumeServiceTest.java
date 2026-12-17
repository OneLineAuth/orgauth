package com.orgauth.authz.app;

import com.orgauth.authz.infra.DecisionVolumeMapper;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 北极星统计口径：排除 SANDBOX、NULL 单列、周窗口按 UTC 周一切。
 *
 * <p>这些口径错了不会报错，只会让"周均判定量"看起来达标——所以每一条都要有断言。</p>
 */
@ExtendWith(MockitoExtension.class)
class DecisionVolumeServiceTest {

    private static final String TENANT = "T-VOL";
    /** 2026-11-12 是周四，本周周一为 2026-11-09。 */
    private static final Instant NOW = Instant.parse("2026-11-12T03:00:00Z");

    @Mock
    private DecisionVolumeMapper mapper;
    @Mock
    private ClockProvider clock;

    private DecisionVolumeService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        when(clock.now()).thenReturn(NOW);
        service = new DecisionVolumeService(mapper, clock);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("排除 SANDBOX；client_id=NULL 单独成行；其余按原样返回")
    void excludesSandboxAndKeepsNullAsOwnRow() {
        List<Map<String, Object>> rows = List.of(
                row("2026-11-09", "crm-prod", 10),
                row("2026-11-09", null, 3),
                row("2026-11-09", CallerContext.SANDBOX, 99),
                row("2026-11-02", "crm-prod", 5));
        when(mapper.weeklyVolume(TENANT, Instant.parse("2026-09-21T00:00:00Z")))
                .thenReturn(rows);

        List<DecisionVolumeDtos.Row> result = service.weekly(8);

        assertThat(result).hasSize(3);
        assertThat(result).extracting(DecisionVolumeDtos.Row::clientId)
                .containsExactly("crm-prod", null, "crm-prod");
        assertThat(result.get(1).decisions()).as("NULL 行不能被合并或丢弃").isEqualTo(3);
        assertThat(result).noneMatch(r -> CallerContext.SANDBOX.equals(r.clientId()));
    }

    @Test
    @DisplayName("weeks 缺省 8；越界收敛到 1..52；窗口起点为对应周的 UTC 周一")
    void clampsWeeksAndComputesMondayWindow() {
        when(mapper.weeklyVolume(TENANT, Instant.parse("2026-11-09T00:00:00Z")))
                .thenReturn(List.of());
        when(mapper.weeklyVolume(TENANT, Instant.parse("2026-09-21T00:00:00Z")))
                .thenReturn(List.of());

        service.weekly(null);
        verify(mapper).weeklyVolume(TENANT, Instant.parse("2026-09-21T00:00:00Z"));

        service.weekly(0);
        verify(mapper).weeklyVolume(TENANT, Instant.parse("2026-11-09T00:00:00Z"));

        service.weekly(999);
        // 52 周窗口：本周周一往前 51 周 = 2025-11-17
        verify(mapper).weeklyVolume(TENANT, Instant.parse("2025-11-17T00:00:00Z"));
    }

    private static Map<String, Object> row(String week, String clientId, long decisions) {
        // HashMap 允许 null value（Map.of 不允许），NULL 行是本用例的重点
        Map<String, Object> row = new HashMap<>();
        row.put("week", week);
        row.put("client_id", clientId);
        row.put("decisions", decisions);
        return row;
    }
}
