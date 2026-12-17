package com.orgauth.authz.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 租户级 PostgreSQL 会话 advisory lock（ADR-018）。
 *
 * <p>快照消费者是"每节点都会跑"的定时任务。多节点下如果两个实例同时消费同一租户，
 * 即使 outbox 有 {@code FOR UPDATE SKIP LOCKED}，不同批次也可能乱序推进 watermark。
 * 因此每个租户在<b>整个 sweep 期间</b>必须只由一个节点持有锁。</p>
 *
 * <p>为什么用会话级锁而不是事务级：一次 sweep 会调用 {@code @Transactional} 的
 * {@link com.orgauth.authz.app.AuthzSnapshotConsumerTx}，锁必须跨事务存活。
 * 这里从连接池借一根独立连接专门持锁，任务结束立刻解锁并归还。</p>
 *
 * <p>抢不到锁不是错误：说明别的节点正在消费该租户，本轮跳过即可（1 秒后下一轮再来），
 * 不重试、不等待、不告警。</p>
 */
@Component
public class AuthzSnapshotTenantLock {

    private static final Logger log = LoggerFactory.getLogger(AuthzSnapshotTenantLock.class);

    /** 锁 key 前缀：把命名空间拼进字符串，避免与其他模块的 advisory lock 撞 key。 */
    static final String KEY_PREFIX = "orgauth.authz.snapshot:";
    static final String TRY_LOCK_SQL = "SELECT pg_try_advisory_lock(hashtextextended(?, 0))";
    static final String UNLOCK_SQL = "SELECT pg_advisory_unlock(hashtextextended(?, 0))";

    private final DataSource dataSource;

    public AuthzSnapshotTenantLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 尝试持有租户锁并执行任务。
     *
     * @return 任务返回值（被消费的事件数）；{@code null} 表示别的节点正持有该租户，
     *         本轮跳过——这不是错误，调用方不应重试或告警。
     */
    public Integer tryRun(String tenantId, TenantTask task) {
        String key = KEY_PREFIX + tenantId;
        try (Connection connection = dataSource.getConnection()) {
            if (!tryLock(connection, key)) {
                return null;
            }
            try {
                return task.run();
            } finally {
                unlock(connection, key);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("快照消费租户锁不可用 tenant=" + tenantId, e);
        }
    }

    private boolean tryLock(Connection connection, String key) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(TRY_LOCK_SQL)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private void unlock(Connection connection, String key) {
        try (PreparedStatement ps = connection.prepareStatement(UNLOCK_SQL)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && !rs.getBoolean(1)) {
                    log.error("快照消费租户锁释放失败（锁不属于当前会话）key={}", key);
                }
            }
        } catch (SQLException e) {
            // 连接池复用时残留会话锁会让该租户永远被跳过；必须显式告警，
            // 但不要因为解锁失败把已经成功的消费结果变成异常。
            log.error("快照消费租户锁释放异常 key={}：{}", key, e.toString());
        }
    }

    /** 任务体：返回本轮被消费的事件数。 */
    @FunctionalInterface
    public interface TenantTask {
        int run();
    }
}
