package com.orgauth.sdk;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MyContextTest {

    @Test
    void parsesEmbeddedMyContext() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/my-context", exchange -> {
            byte[] body = ("{\"data\":{\"party_id\":\"P-1\",\"party_name\":\"Chen\","
                    + "\"tenant_id\":\"T-1\",\"role_codes\":[\"R1\"],"
                    + "\"permissions\":[\"org:read\"],\"view_code\":\"ADMIN\","
                    + "\"visible_org_ids\":[\"A\",\"B\"],\"visible_org_count\":2,"
                    + "\"scope_reason\":\"SCOPED\",\"policy_version\":\"7\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OrgAuthClient client = new OrgAuthClient(
                    "http://127.0.0.1:" + port, "T-1", Duration.ofSeconds(2));
            OrgAuthClient.MyContextResult ctx = client.myContext("P-1", "org:read", "ADMIN");
            assertEquals("P-1", ctx.partyId());
            assertEquals(1, ctx.roleCodes().size());
            assertEquals(2, ctx.visibleOrgIds().size());
            assertEquals("7", ctx.policyVersion());
            assertTrue(ctx.permissions().contains("org:read"));
        } finally {
            server.stop(0);
        }
    }
}
