package com.orgauth.sdk;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OrgSnapshotLoadTest {

    @Test
    void loadsEdgesFromServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/org-snapshot", exchange -> {
            byte[] body = ("{\"data\":{\"view_code\":\"ADMIN\",\"edges\":["
                    + "{\"org_unit_id\":\"A\",\"parent_id\":null},"
                    + "{\"org_unit_id\":\"B\",\"parent_id\":\"A\"}]}}")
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
                    "http://127.0.0.1:" + port, "T-ACME", Duration.ofSeconds(2));
            OrgSnapshot snapshot = client.loadOrgSnapshot("ADMIN");
            assertEquals(2, snapshot.size());
            assertEquals(2, snapshot.subtreeIds("A").size());
        } finally {
            server.stop(0);
        }
    }
}
