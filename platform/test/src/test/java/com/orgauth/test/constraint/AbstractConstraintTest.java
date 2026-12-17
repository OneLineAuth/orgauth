package com.orgauth.test.constraint;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 约束集成测试基类：容器启动、连接获取、SQL 执行、断言辅助、最小测试数据构造。
 *
 * <p><b>断言纪律</b>：子类只允许断言"数据库做了什么"——SQLState、约束名、行数、可见性。
 * 不允许断言 service 方法的返回值，也不允许因为"服务层会兜底"就放宽数据库断言。</p>
 *
 * <p><b>DDL 纪律</b>：本模块不携带任何建表/约束/策略语句，schema 全部来自
 * {@code platform/sql/}（V1-V8，见 {@link PgFixture}）。基类里只有 INSERT 测试数据的方法，
 * 一旦有人往这里加 DDL，就说明夹具又开始和生产分叉了。</p>
 *
 * <p>每个测试用独立的 {@code tenant_id}（{@code "T" + uid()}），在共享容器里互不干扰：
 * 排他约束、部分唯一索引都是按 tenant 分区的。</p>
 */
@Tag("constraint")
abstract class AbstractConstraintTest {

    /** UAT-7 直接点名的固定租户（RLS 用例会显式建它）。 */
    protected static final String TENANT_T001 = "T001";
    protected static final String TENANT_T002 = "T002";

    @BeforeAll
    static void startDatabase() {
        PgFixture.ensureStarted();
    }

    protected Connection newSuperConnection() throws SQLException {
        return PgFixture.connectSuper();
    }

    protected Connection newAppConnection() throws SQLException {
        return PgFixture.connectApp();
    }

    /** 生成 12 位业务主键（VARCHAR(32)，雪花转字符串的替身）。 */
    protected static String uid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    }

    protected static String newTenant() {
        return "T" + uid();
    }

    protected static String newOrgCode() {
        return "O" + uid();
    }

    /** 测试一律用 UTC 绝对时刻，避免本地时区把"闭开区间"测歪。 */
    protected static Timestamp ts(String isoTimestamp) {
        return Timestamp.from(Instant.parse(isoTimestamp));
    }

    // ---------------------------------------------------------------------
    // 测试数据（只有 INSERT，没有 DDL）
    // ---------------------------------------------------------------------

    /** 建租户；tenant 是几乎所有业务表的 FK 根，任何用例都先调它。 */
    protected static String seedTenant(Connection connection) throws SQLException {
        String tenantId = newTenant();
        update(connection, """
                INSERT INTO orgauth_core.tenant (tenant_id, tenant_name, policy_version, license_status, is_active)
                VALUES (?, ?, 1, 'ACTIVE', TRUE)
                ON CONFLICT (tenant_id) DO NOTHING
                """, tenantId, "约束测试租户-" + tenantId);
        ensureTenantRoot(connection, tenantId);
        return tenantId;
    }

    /**
     * ADR-015 / V26：租户必须有 1 个 ROOT 隔离单元，否则 BEFORE INSERT 触发器
     * 会按 fail-closed 拒绝任何 org_unit 插入。
     *
     * <p><b>为什么集中在基类：</b>夹具的每个用例都会先 seedTenant；如果让各用例自己
     * 补 ROOT，总有漏写的一个，而且会把“租户开通”这件事散落到测试里。这里与
     * {@code platform/sql/ops/ensure-tenant-root.sql} 保持同一口径：已存在则跳过。</p>
     */
    protected static void ensureTenantRoot(Connection connection, String tenantId) throws SQLException {
        String rootUnitId = "IU-ROOT-" + (tenantId.length() <= 24
                ? tenantId
                : tenantId.substring(0, 12));
        update(connection, """
                INSERT INTO orgauth_org.isolation_unit
                    (isolation_unit_id, tenant_id, unit_code, unit_name,
                     parent_unit_id, path, depth, is_root, is_active)
                SELECT ?, ?, 'ROOT', '隔离根单元', NULL, 'ROOT'::ltree, 1, TRUE, TRUE
                 WHERE NOT EXISTS (
                       SELECT 1 FROM orgauth_org.isolation_unit
                        WHERE tenant_id = ? AND is_root)
                ON CONFLICT DO NOTHING
                """, rootUnitId, tenantId, tenantId);
    }

    /** 建人员主体，返回 party_id。 */
    protected static String seedParty(Connection connection, String tenantId) throws SQLException {
        String partyId = "P-" + uid();
        update(connection, """
                INSERT INTO orgauth_core.party (party_id, tenant_id, party_code, party_type, name)
                VALUES (?, ?, ?, 'PERSON', ?)
                """, partyId, tenantId, "PC-" + partyId, "测试人员" + partyId);
        return partyId;
    }

    /** 建法人主体，返回 legal_entity_id。 */
    protected static String seedLegalEntity(Connection connection, String tenantId) throws SQLException {
        String legalEntityId = "LE-" + uid();
        update(connection, """
                INSERT INTO orgauth_core.legal_entity (legal_entity_id, tenant_id, legal_name, is_active)
                VALUES (?, ?, ?, TRUE)
                """, legalEntityId, tenantId, "测试法人" + legalEntityId);
        return legalEntityId;
    }

    /**
     * 建组织节点（时态表：PK = org_unit_id + version_no）。
     * validTo / transactionTo 允许传 {@code "infinity"}（SQL 侧 CAST 成 timestamptz）。
     */
    protected static void seedOrgUnit(Connection connection, String tenantId, String orgUnitId,
                                      String orgCode, String orgNature, String legalEntityId,
                                      Timestamp validFrom, Object validTo,
                                      int versionNo, Timestamp transactionFrom, Object transactionTo)
            throws SQLException {
        update(connection, """
                INSERT INTO orgauth_org.org_unit
                  (org_unit_id, tenant_id, org_code, org_name, org_nature, legal_entity_id,
                   lifecycle_status, record_status, version_no,
                   valid_from, valid_to, transaction_from, transaction_to)
                VALUES (?, ?, ?, ?, ?, ?, 'NORMAL', 'ACTIVE', ?,
                        CAST(? AS timestamptz), CAST(? AS timestamptz),
                        CAST(? AS timestamptz), CAST(? AS timestamptz))
                """, orgUnitId, tenantId, orgCode, "测试节点-" + orgNature, orgNature, legalEntityId,
                versionNo, validFrom, validTo, transactionFrom, transactionTo);
        ensureOrgIsolationSnapshot(connection, tenantId, orgUnitId);
    }

    /**
     * ADR-015：生产环境由 outbox 消费者把“当前归属”投影成 authz 当前快照；
     * 约束 IT 不经消费者，故在夹具里补同口径快照，保证跑完 IT 后 verify.sql 的
     * “快照缺行数=0”仍然成立。只投影快照，不写 org_isolation_membership。
     */
    protected static void ensureOrgIsolationSnapshot(Connection connection, String tenantId, String orgUnitId)
            throws SQLException {
        update(connection, """
                INSERT INTO orgauth_authz.authz_org_isolation_snapshot
                    (tenant_id, org_unit_id, version_no, isolation_unit_id, isolation_path,
                     record_status, valid_from, valid_to,
                     transaction_from, transaction_to, source_message_id, synced_at)
                SELECT m.tenant_id, m.org_unit_id, u.version_no, m.isolation_unit_id, iu.path,
                       m.record_status, m.valid_from, m.valid_to,
                       now(), 'infinity'::timestamptz, NULL, now()
                  FROM orgauth_org.org_isolation_membership m
                  JOIN orgauth_org.org_unit u
                    ON u.tenant_id = m.tenant_id
                   AND u.org_unit_id = m.org_unit_id
                   AND u.transaction_to = 'infinity'::timestamptz
                  JOIN orgauth_org.isolation_unit iu
                    ON iu.tenant_id = m.tenant_id
                   AND iu.isolation_unit_id = m.isolation_unit_id
                 WHERE m.tenant_id = ?
                   AND m.org_unit_id = ?
                   AND m.transaction_to = 'infinity'::timestamptz
                   AND NOT EXISTS (
                         SELECT 1 FROM orgauth_authz.authz_org_isolation_snapshot s
                          WHERE s.tenant_id = m.tenant_id
                            AND s.org_unit_id = m.org_unit_id
                            AND s.transaction_to = 'infinity'::timestamptz)
                ON CONFLICT DO NOTHING
                """, tenantId, orgUnitId);
    }

    /** 最常用的一档：当前认知行、版本 1、自动生成 org_code。 */
    protected static void seedOrgUnit(Connection connection, String tenantId, String orgUnitId,
                                      String orgNature, String legalEntityId,
                                      Timestamp validFrom, Object validTo) throws SQLException {
        seedOrgUnit(connection, tenantId, orgUnitId, newOrgCode(), orgNature, legalEntityId,
                validFrom, validTo);
    }

    /** 指定 org_code（U01 编码唯一性用例需要），当前认知行、版本 1。 */
    protected static void seedOrgUnit(Connection connection, String tenantId, String orgUnitId,
                                      String orgCode, String orgNature, String legalEntityId,
                                      Timestamp validFrom, Object validTo) throws SQLException {
        seedOrgUnit(connection, tenantId, orgUnitId, orgCode, orgNature, legalEntityId,
                validFrom, validTo, 1, validFrom, "infinity");
    }

    // ---------------------------------------------------------------------
    // SQL 执行与断言辅助
    // ---------------------------------------------------------------------

    protected static int update(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            return statement.executeUpdate();
        }
    }

    protected static long count(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new AssertionError("聚合查询没有返回行: " + sql);
                }
                return resultSet.getLong(1);
            }
        }
    }

    protected static String string(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    protected static boolean booleanValue(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new AssertionError("布尔查询没有返回行: " + sql);
                }
                return resultSet.getBoolean(1);
            }
        }
    }

    protected static List<String> strings(Connection connection, String sql, Object... args) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    values.add(resultSet.getString(1));
                }
            }
        }
        return values;
    }

    private static void bind(PreparedStatement statement, Object... args) throws SQLException {
        for (int index = 0; index < args.length; index++) {
            statement.setObject(index + 1, args[index]);
        }
    }

    /**
     * 执行一条"期望被数据库拒绝"的语句，返回捕获到的 {@link SQLException}。
     * 语句居然成功 → 直接判失败，不允许把"没拦住"写成 assume/skip。
     */
    protected static SQLException catchSqlException(SqlAction action) {
        try {
            action.run();
        } catch (SQLException e) {
            return e;
        }
        throw new AssertionError("期望数据库拒绝该写入，但语句执行成功——防篡改约束未生效");
    }

    @FunctionalInterface
    protected interface SqlAction {
        void run() throws SQLException;
    }
}
