package com.orgauth.authz.app;

import com.orgauth.aiquery.FieldPolicyProjector;
import com.orgauth.aiquery.RowFilterSqlTranslator;
import com.orgauth.aiquery.retrieval.Ranker;
import com.orgauth.authz.infra.ResourceOwnershipMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RetrievalGatewayCheckRequestTest {

    private static RetrievalGateway gateway(ResourceOwnershipMapper ownership) {
        RetrievalGateway gateway = new RetrievalGateway(
                mock(AuthorizationAppService.class), mock(Ranker.class),
                mock(RowFilterSqlTranslator.class), mock(FieldPolicyProjector.class),
                mock(RetrievalGateway.SqlExecutor.class));
        ReflectionTestUtils.setField(gateway, "ownershipResolver", ownership);
        return gateway;
    }

    @Test
    void orgIdComesFromOwnershipNotParty() {
        ResourceOwnershipMapper ownership = mock(ResourceOwnershipMapper.class);
        when(ownership.find("T-DEMO", "kb", "kb.chunk")).thenReturn(Map.of("org_id", "OU-PLANTA"));
        RetrievalGateway.Command cmd = new RetrievalGateway.Command(
                "T-DEMO", "P-ZHANGWEI", null, "kb.chunk", null, 2, false);

        CheckDtos.Request request = ReflectionTestUtils.invokeMethod(
                gateway(ownership), "checkRequest", cmd);

        assertEquals("OU-PLANTA", request.resource().contextAttributes().get("org_id"));
        assertNotEquals("P-ZHANGWEI", request.resource().contextAttributes().get("org_id"));
    }

    @Test
    void unownedViewFailsClosed() {
        ResourceOwnershipMapper ownership = mock(ResourceOwnershipMapper.class);
        when(ownership.find("T-DEMO", "kb", "kb.chunk")).thenReturn(null);
        RetrievalGateway.Command cmd = new RetrievalGateway.Command(
                "T-DEMO", "P-ZHANGWEI", null, "kb.chunk", null, 2, false);

        RetrievalGateway.RetrievalException ex = assertThrows(RetrievalGateway.RetrievalException.class,
                () -> ReflectionTestUtils.invokeMethod(gateway(ownership), "checkRequest", cmd));

        assertEquals(409, ex.status());
        assertEquals("RETRIEVAL_VIEW_UNOWNED", ex.reason());
    }
}
