package com.orgauth.org.app;

import com.orgauth.common.exception.BizException;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.domain.OrgHierarchy;
import com.orgauth.org.domain.OrgUnitRepository;
import com.orgauth.org.infra.ChangeEventMapper;
import com.orgauth.org.infra.OrgHierarchyMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** BUG-008：重复 LEVEL_CHANGE（目标父=当前父）物化应幂等成功，不调用 move。 */
class ChangeMaterializeTxTest {

    @Test
    void duplicateLevelChangeWithSatisfiedParentIsIdempotent() {
        ChangeEventMapper mapper = mock(ChangeEventMapper.class);
        OrgUnitRepository units = mock(OrgUnitRepository.class);
        MoveExecutionService move = mock(MoveExecutionService.class);
        ClockProvider clock = mock(ClockProvider.class);
        ChangeExecutionLogWriter log = mock(ChangeExecutionLogWriter.class);
        OrgHierarchyMapper hierarchy = mock(OrgHierarchyMapper.class);

        Map<String, Object> change = new HashMap<>();
        change.put("changeId", "CHG-DUP");
        change.put("changeType", "LEVEL_CHANGE");
        change.put("effectDate", "2026-12-12");
        change.put("targetOrgUnitId", "OU-CHILD");
        when(mapper.selectDueChange("T-DEMO", "CHG-DUP")).thenReturn(change);
        when(mapper.selectOrgMappingTarget("T-DEMO", "CHG-DUP", "OU-CHILD"))
                .thenReturn("OU-NEWPARENT");
        OrgHierarchy current = new OrgHierarchy();
        current.setParentId("OU-NEWPARENT");
        when(hierarchy.selectCurrentByChildAllViews("T-DEMO", "OU-CHILD"))
                .thenReturn(List.of(current));
        when(clock.now()).thenReturn(Instant.parse("2026-12-12T00:00:00Z"));
        when(mapper.markMaterialized(eq("T-DEMO"), eq("CHG-DUP"), anyString(), any()))
                .thenReturn(1);

        ChangeMaterializeTx tx = new ChangeMaterializeTx(
                mapper, units, move, clock, log, hierarchy);

        assertEquals(1, tx.materializeOne("T-DEMO", "CHG-DUP"));
        verify(move, never()).move(anyString(), anyString(), any(), anyString());
        verify(mapper).markMaterialized(eq("T-DEMO"), eq("CHG-DUP"), anyString(), any());
    }
}
