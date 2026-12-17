package com.orgauth.common.web;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 轻量健康检查：/health 不鉴权；数据库不可用时 503。 */
@RestController
public class HealthController {

    private final JdbcTemplate jdbcTemplate;

    public HealthController(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("time", Instant.now().toString());
        try {
            Integer one = jdbcTemplate.queryForObject("select 1", Integer.class);
            body.put("db", one != null && one == 1 ? "UP" : "DOWN");
            if (one == null || one != 1) {
                body.put("status", "DOWN");
                return ResponseEntity.status(503).body(body);
            }
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            body.put("status", "DOWN");
            body.put("db", "DOWN");
            body.put("error", e.getClass().getSimpleName());
            return ResponseEntity.status(503).body(body);
        }
    }
}
