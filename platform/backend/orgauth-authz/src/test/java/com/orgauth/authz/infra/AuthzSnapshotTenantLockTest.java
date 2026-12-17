package com.orgauth.authz.infra;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-018 §2：租户锁必须"抢到才跑、抢不到整轮跳过、跑完必解锁"。
 */
@ExtendWith(MockitoExtension.class)
class AuthzSnapshotTenantLockTest {

    @Mock
    private DataSource dataSource;
    @Mock
    private Connection connection;
    @Mock
    private PreparedStatement tryLockStatement;
    @Mock
    private PreparedStatement unlockStatement;
    @Mock
    private ResultSet tryLockResult;
    @Mock
    private ResultSet unlockResult;

    @Test
    @DisplayName("抢到锁：执行任务、返回消费数、finally 解锁并归还连接")
    void runsTaskAndUnlocksWhenLockAcquired() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(AuthzSnapshotTenantLock.TRY_LOCK_SQL))
                .thenReturn(tryLockStatement);
        when(tryLockStatement.executeQuery()).thenReturn(tryLockResult);
        when(tryLockResult.next()).thenReturn(true);
        when(tryLockResult.getBoolean(1)).thenReturn(true);
        when(connection.prepareStatement(AuthzSnapshotTenantLock.UNLOCK_SQL))
                .thenReturn(unlockStatement);
        when(unlockStatement.executeQuery()).thenReturn(unlockResult);
        when(unlockResult.next()).thenReturn(true);
        when(unlockResult.getBoolean(1)).thenReturn(true);

        AtomicInteger ran = new AtomicInteger();
        Integer applied = new AuthzSnapshotTenantLock(dataSource)
                .tryRun("T1", () -> { ran.incrementAndGet(); return 7; });

        assertThat(applied).isEqualTo(7);
        assertThat(ran).hasValue(1);
        verify(tryLockStatement).setString(1, AuthzSnapshotTenantLock.KEY_PREFIX + "T1");
        // 同一个租户的锁 key 在加锁/解锁两处必须完全一致
        verify(unlockStatement).setString(1, AuthzSnapshotTenantLock.KEY_PREFIX + "T1");
        verify(connection).close();
    }

    @Test
    @DisplayName("锁竞争：抢不到锁时不执行任务、不解锁、不抛异常")
    void skipsWithoutRunningWhenLockHeldByOtherNode() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(AuthzSnapshotTenantLock.TRY_LOCK_SQL))
                .thenReturn(tryLockStatement);
        when(tryLockStatement.executeQuery()).thenReturn(tryLockResult);
        when(tryLockResult.next()).thenReturn(true);
        when(tryLockResult.getBoolean(1)).thenReturn(false);

        AtomicInteger ran = new AtomicInteger();
        Integer applied = new AuthzSnapshotTenantLock(dataSource)
                .tryRun("T1", () -> { ran.incrementAndGet(); return 1; });

        assertThat(applied).isNull();
        assertThat(ran).hasValue(0);
        verify(connection, never()).prepareStatement(AuthzSnapshotTenantLock.UNLOCK_SQL);
        verify(connection).close();
    }

    @Test
    @DisplayName("任务抛异常也必须解锁，避免租户被永久跳过")
    void unlocksEvenWhenTaskFails() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(AuthzSnapshotTenantLock.TRY_LOCK_SQL))
                .thenReturn(tryLockStatement);
        when(tryLockStatement.executeQuery()).thenReturn(tryLockResult);
        when(tryLockResult.next()).thenReturn(true);
        when(tryLockResult.getBoolean(1)).thenReturn(true);
        when(connection.prepareStatement(AuthzSnapshotTenantLock.UNLOCK_SQL))
                .thenReturn(unlockStatement);
        when(unlockStatement.executeQuery()).thenReturn(unlockResult);
        when(unlockResult.next()).thenReturn(false);

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        new AuthzSnapshotTenantLock(dataSource).tryRun("T1", () -> {
                            throw new IllegalStateException("boom");
                        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("boom");

        verify(unlockStatement).executeQuery();
    }
}
