package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthMeMapper;
import com.orgauth.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/** S5：{@code /auth/me} 保留 policy_version，并新增 current_policy_version 供前端缓存失效用。 */
@ExtendWith(MockitoExtension.class)
class AuthMeAppServicePolicyVersionTest {

    private static final String TENANT = "T-PV";
    private static final String PARTY = "P-PV";

    @Mock
    private AuthMeMapper mapper;

    private AuthMeAppService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT);
        service = new AuthMeAppService(mapper);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("新旧字段共存：两个版本字段都回带，且值一致")
    void carriesBothPolicyVersionFields() {
        when(mapper.selectPartyName(TENANT, PARTY)).thenReturn("Chen");
        when(mapper.selectRoles(TENANT, PARTY)).thenReturn(List.of());
        when(mapper.selectPermissionCodes(TENANT, PARTY)).thenReturn(List.of());
        when(mapper.selectViews(TENANT)).thenReturn(List.of());
        when(mapper.selectPolicyVersion(TENANT)).thenReturn(15);

        AuthMeAppService.AuthMeView view = service.currentUser(PARTY);

        assertEquals(15, view.policyVersion().intValue(), "旧字段必须保留");
        assertEquals(15, view.currentPolicyVersion().intValue(), "新字段供前端缓存对账");
        assertTrue(view.asOfModeAllowed());
    }
}
