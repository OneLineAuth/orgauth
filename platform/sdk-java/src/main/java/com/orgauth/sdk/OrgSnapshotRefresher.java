package com.orgauth.sdk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 组织快照周期对账器。
 *
 * <p>用法：</p>
 * <pre>
 * try (OrgSnapshotRefresher refresher =
 *          new OrgSnapshotRefresher(client, "ADMIN", Duration.ofMinutes(5))) {
 *     refresher.start();
 *     OrgSnapshot snapshot = refresher.current();
 * }
 * </pre>
 *
 * <p>刷新失败保留上次快照，不把空快照覆盖上去；首次就失败则 current 为空快照，
 * 业务方按 fail-closed 处理。</p>
 */
public final class OrgSnapshotRefresher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OrgSnapshotRefresher.class);

    private final OrgAuthClient client;
    private final String viewCode;
    private final Duration interval;
    private final ScheduledExecutorService executor;
    private final AtomicReference<OrgSnapshot> current;
    private volatile String lastError;

    public OrgSnapshotRefresher(OrgAuthClient client, String viewCode, Duration interval) {
        this.client = Objects.requireNonNull(client, "client 不能为空");
        this.viewCode = viewCode == null || viewCode.isBlank() ? "ADMIN" : viewCode;
        this.interval = Objects.requireNonNull(interval, "interval 不能为空");
        this.current = new AtomicReference<>(OrgSnapshot.builder(this.viewCode).build());
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "orgauth-org-snapshot-refresher");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        refresh();
        long millis = Math.max(1000L, interval.toMillis());
        executor.scheduleWithFixedDelay(this::refresh, millis, millis, TimeUnit.MILLISECONDS);
    }

    public void refresh() {
        try {
            OrgSnapshot loaded = client.loadOrgSnapshot(viewCode);
            if (loaded.size() > 0) {
                current.set(loaded);
                lastError = null;
                log.info("OrgAuth组织快照已刷新 view={} nodes={}", viewCode, loaded.size());
            } else {
                lastError = "empty snapshot";
                log.warn("OrgAuth组织快照为空，保留上次快照 view={}", viewCode);
            }
        } catch (Exception e) {
            lastError = e.getMessage();
            log.warn("OrgAuth组织快照刷新失败，保留上次快照：{}", e.toString());
        }
    }

    public OrgSnapshot current() {
        return current.get();
    }

    public String lastError() {
        return lastError;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
