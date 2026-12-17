package com.orgauth.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AdminTokenServiceTest {

    private final AdminTokenService service =
            new AdminTokenService(new ObjectMapper(), "test-secret");

    @Test
    void issueAndVerify() {
        String token = service.issue("T-1", "P-1", "platform_admin", 60);

        AdminTokenService.Claims claims = service.verify(token);

        assertThat(claims).isNotNull();
        assertThat(claims.tenantId()).isEqualTo("T-1");
        assertThat(claims.partyId()).isEqualTo("P-1");
        assertThat(claims.role()).isEqualTo("platform_admin");
        assertThat(claims.expiresAt()).isGreaterThan(System.currentTimeMillis() / 1000);
    }

    @Test
    void rejectsTamperedOrExpiredToken() {
        assertThat(service.verify("not-a-token")).isNull();
        assertThat(service.verify("a.b.c")).isNull();
        assertThat(service.verify(service.issue("T-1", "P-1", "auditor", -1))).isNull();
    }

    @Test
    void rejectsTokenSignedWithAnotherSecret() {
        AdminTokenService other = new AdminTokenService(new ObjectMapper(), "other-secret");
        String token = other.issue("T-1", "P-1", "platform_admin", 60);

        assertThat(service.verify(token)).isNull();
    }
}
