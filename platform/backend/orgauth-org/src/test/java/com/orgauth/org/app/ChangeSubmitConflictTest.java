package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.contract.change.ChangeConflictData;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.ChangeEventMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 同一部门已有进行中变更时，必须返回契约码 TS-CNG-1001 + data 三字段。 */
class ChangeSubmitConflictTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void activeChangeReturnsContractConflictCodeAndData() {
        TenantContext.set("T-DEMO");
        ChangeEventMapper mapper = mock(ChangeEventMapper.class);
        when(mapper.selectActiveChangeId("T-DEMO", "OU-1")).thenReturn("CHG-1");
        when(mapper.selectChangeNo("T-DEMO", "CHG-1")).thenReturn("CHG-20261209-000001");
        Map<String, Object> active = new HashMap<>();
        active.put("status", "PENDING");
        active.put("operator", "alice");
        when(mapper.selectChange("T-DEMO", "CHG-1")).thenReturn(active);

        ChangeSubmitService service = new ChangeSubmitService(mapper,
                mock(ChangePreviewService.class), mock(IdGenerator.class), mock(ClockProvider.class),
                mock(ChangeExecutionLogWriter.class), mock(AuditTrail.class));

        BizException ex = assertThrows(BizException.class, () -> service.submit(
                new ChangeDtos.SubmitRequest("SPLIT", "OU-1", List.of(), "2026-12-10", null)));

        assertEquals("TS-CNG-1001", ex.getCode());
        assertEquals(409, ex.getHttpStatus());
        assertNotNull(ex.getData());
        assertTrue(ex.getData() instanceof ChangeConflictData);
        ChangeConflictData data = (ChangeConflictData) ex.getData();
        assertEquals("CHG-20261209-000001", data.conflictChangeNo());
        assertEquals("PENDING", data.status());
        assertEquals("alice", data.operator());
    }
}
