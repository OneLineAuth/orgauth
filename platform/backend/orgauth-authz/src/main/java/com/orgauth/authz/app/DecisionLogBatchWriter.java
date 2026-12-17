package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import com.orgauth.authz.infra.DecisionLogEntry;
import com.orgauth.common.temporal.TemporalConstants;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 批量落库（ADR-018 §3）：JDBC {@code batchUpdate}，一个事务一次提交。
 *
 * <p><b>为什么从"多行 INSERT"改成 JDBC batchUpdate</b>：v1.4 的多行 INSERT 在
 * {@code batch-size=100} × {@code 200ms} 时每秒只能落 500 条，32 线程实测
 * 2,500–5,000 QPS 直接把队列打满并触发大量同步降级（见 {@link DecisionLogWriter} 类注释）。
 * 现在由 {@link DecisionLogWriter} 按 {@code write-chunk-size}（默认 100 行）切块，
 * 每块一条 JDBC batch 语句、一个事务提交；调用方用 {@code flush-threads} 个线程并行提交不同块。</p>
 *
 * <p><b>可靠性</b>：{@code @Transactional}（由 app 层方法承载）保证整批要么全落、要么全不落；
 * 失败时调用方 {@code DecisionLogWriter} 把原批次整体重新入队，不会出现"一半进库、一半重试"
 * 导致的重复。RLS 需要的 {@code SET LOCAL app.current_tenant} 由
 * {@code TenantRlsInterceptor} 在同一个事务/连接上先执行。</p>
 *
 * <p>列清单、jsonb 转换、参数顺序必须与 {@link AuthzDecisionLogMapper#insert} 逐列一致；
 * 改一处就要同步改另一处（有测试断言条数与列值）。</p>
 */
@Component
public class DecisionLogBatchWriter {

    /**
     * 30 列，顺序与 {@link AuthzDecisionLogMapper#insert} 完全一致。
     * jsonb 列显式 CAST，空串/非法 JSON 的行为与单条写保持一致（数据库报错 → 整批重试）。
     *
     * <p><b>改列清单时必须同时改这里和 Mapper 的两处 INSERT</b>（单条 + 批量）：这份 SQL 是
     * 抄来的第三份，漏改的表现不是编译错误，而是"列永远为 NULL"——Agent 能力 的
     * {@code agent_id/on_behalf_of/delegation_id} 就在这里踩过一次（验收时查日志才发现全空）。</p>
     */
    private static final String INSERT_SQL = """
            INSERT INTO orgauth_authz.authz_decision_log
                (log_id, tenant_id, party_id, request_payload, decision,
                 latency_ms, policy_version, trace_id,
                 created_by, created_at, updated_by, updated_at,
                 client_id, decision_path, as_of, as_known_at, action_code,
                 subject_isolation_unit_id, resource_isolation_unit_id, penetration_grant_id,
                 collection_id, collection_version, filtered_out_count, spi_used,
                 position_id, grant_sources, agent_id, on_behalf_of, delegation_id, approval_ticket_id)
            VALUES
                (?, ?, ?, CAST(? AS jsonb), ?,
                 ?, ?, ?,
                 ?, ?, ?, ?,
                 ?, ?, ?, ?, ?,
                 ?, ?, ?,
                 ?, ?, ?, CAST(? AS jsonb),
                 ?, CAST(? AS jsonb), ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;

    public DecisionLogBatchWriter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public int write(List<DecisionLogEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        long started = System.nanoTime();
        jdbcTemplate.batchUpdate(INSERT_SQL, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int index) throws SQLException {
                bind(ps, entries.get(index));
            }

            @Override
            public int getBatchSize() {
                return entries.size();
            }
        });
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        if (elapsedMs >= 500L) {
            // 只在真正异常时留痕（正常单批 100 条在本机 < 50ms）；带行数便于容量规划。
            org.slf4j.LoggerFactory.getLogger(DecisionLogBatchWriter.class)
                    .warn("决策日志批量插入偏慢 rows={} execMs={}", entries.size(), elapsedMs);
        }
        // batchUpdate 的逐条计数在 reWriteBatchedInserts 下可能是 SUCCESS_NO_INFO(-2)；
        // 事务已提交成功，按入参条数返回，调用方据此累计 flushed。
        return entries.size();
    }

    private static void bind(PreparedStatement ps, DecisionLogEntry e) throws SQLException {
        ps.setString(1, e.getLogId());
        ps.setString(2, e.getTenantId());
        ps.setString(3, e.getPartyId());
        ps.setString(4, e.getPayload());
        ps.setString(5, e.getDecision());
        ps.setInt(6, e.getLatencyMs());
        ps.setLong(7, e.getPolicyVersion());
        ps.setString(8, e.getTraceId());
        ps.setString(9, e.getActorId());
        setInstant(ps, 10, e.getNow());
        ps.setString(11, e.getActorId());
        setInstant(ps, 12, e.getNow());
        ps.setString(13, e.getClientId());
        ps.setString(14, e.getDecisionPath());
        setInstant(ps, 15, e.getAsOf());
        setInstant(ps, 16, e.getAsKnownAt());
        ps.setString(17, e.getActionCode());
        ps.setString(18, e.getSubjectIsolationUnitId());
        ps.setString(19, e.getResourceIsolationUnitId());
        ps.setString(20, e.getPenetrationGrantId());
        ps.setString(21, e.getCollectionId());
        setInteger(ps, 22, e.getCollectionVersion());
        setInteger(ps, 23, e.getFilteredOutCount());
        ps.setString(24, e.getSpiUsed());
        ps.setString(25, e.getPositionId());
        ps.setString(26, e.getGrantSources());
        // Agent 与委托 / V38：Agent 三列（普通请求为 NULL，与"字段不存在"同义）
        ps.setString(27, e.getAgentId());
        ps.setString(28, e.getOnBehalfOf());
        ps.setString(29, e.getDelegationId());
        // 审批闸门 / V40：审批工单（仅 REQUIRE_APPROVAL 非空）
        ps.setString(30, e.getApprovalTicketId());
    }

    private static void setInstant(PreparedStatement ps, int index, java.time.Instant value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
        } else if (TemporalConstants.isInfinity(value)) {
            // 与 MyBatis 的 TemporalInstantTypeHandler 保持一致：哨兵值写成 PG 的 'infinity'。
            ps.setObject(index, TemporalConstants.INFINITY_SQL, Types.OTHER);
        } else {
            // PgJDBC 42.6.2 不支持 setObject(Instant)（"Can't infer the SQL type"）。
            // 绑定 UTC 的 OffsetDateTime → timestamptz，按瞬时值落库，不受 JVM/会话时区影响。
            ps.setObject(index, OffsetDateTime.ofInstant(value, ZoneOffset.UTC));
        }
    }

    private static void setInteger(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }
}
