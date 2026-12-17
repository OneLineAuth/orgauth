package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzDecisionLogMapper;
import org.apache.ibatis.annotations.Insert;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 决策日志的三处 INSERT 必须<b>逐列一致</b>。
 *
 * <p><b>为什么必须有这条测试：</b>这张表有三份 INSERT 文本——Mapper 的单条、Mapper 的批量、
 * 以及 {@code DecisionLogBatchWriter} 里手写的 JDBC 批量 SQL。三份都在，谁也不 import 谁，
 * 增加一列时漏改任一份的后果都<b>不是编译错误</b>，而是"那一列永远是 NULL"。
 *
 * <p>Agent 能力 就真实踩过一次：{@code agent_id/on_behalf_of/delegation_id} 加到了 Mapper 的两处，
 * 忘了 {@code DecisionLogBatchWriter}；单测全绿，直到真库验收时查 {@code authz_decision_log}
 * 才发现三列全空。本测试把这种"静默丢列"变成构建失败。</p>
 */
class DecisionLogColumnConsistencyTest {

    /** 期望出现在三处 INSERT 里的全部列（顺序即绑定顺序）。 */
    private static final List<String> EXPECTED_COLUMNS = List.of(
            "log_id", "tenant_id", "party_id", "request_payload", "decision",
            "latency_ms", "policy_version", "trace_id",
            "created_by", "created_at", "updated_by", "updated_at",
            "client_id", "decision_path", "as_of", "as_known_at", "action_code",
            "subject_isolation_unit_id", "resource_isolation_unit_id", "penetration_grant_id",
            "collection_id", "collection_version", "filtered_out_count", "spi_used",
            "position_id", "grant_sources", "agent_id", "on_behalf_of", "delegation_id",
            "approval_ticket_id");

    @Test
    @DisplayName("单条 INSERT（Mapper#insert）列清单与期望逐列一致")
    void singleInsertColumns() {
        assertEquals(EXPECTED_COLUMNS, columnsOf(mapperInsertSql("insert")));
    }

    @Test
    @DisplayName("批量 INSERT（Mapper#insertBatch）列清单与期望逐列一致")
    void batchInsertColumns() {
        assertEquals(EXPECTED_COLUMNS, columnsOf(mapperInsertSql("insertBatch")));
    }

    @Test
    @DisplayName("DecisionLogBatchWriter 的手写 SQL 列清单与期望逐列一致，且占位符数量匹配")
    void batchWriterColumns() throws Exception {
        Field field = DecisionLogBatchWriter.class.getDeclaredField("INSERT_SQL");
        field.setAccessible(true);
        String sql = (String) field.get(null);

        assertEquals(EXPECTED_COLUMNS, columnsOf(sql));
        // 26 → 30：占位符数量必须与列数一致，否则 setString(29, ...) 会越界/错位
        assertEquals(EXPECTED_COLUMNS.size(), countPlaceholders(sql),
                "占位符数量必须等于列数（漏改一处就是静默丢列或绑定错位）");
    }

    // ------------------------------------------------------------------ helpers

    /**
     * 按方法名 + {@code @Insert} 找 SQL，不按参数类型找：参数清单会随加列而变，
     * 写死类型等于让"加了一列"这件事先在测试里报 NoSuchMethod，掩盖真正要断言的列清单。
     */
    private static String mapperInsertSql(String methodName) {
        for (Method method : AuthzDecisionLogMapper.class.getMethods()) {
            if (method.getName().equals(methodName) && method.getAnnotation(Insert.class) != null) {
                return String.join("\n", method.getAnnotation(Insert.class).value());
            }
        }
        throw new IllegalStateException("找不到带 @Insert 的方法：" + methodName);
    }

    /**
     * 从 INSERT 语句里取出列清单。
     *
     * <p>不用正则跨行匹配整段 SQL：三份 SQL 的书写换行各不相同，按"第一个 '(' 到对应 ')'
     * 之后紧跟 VALUES"来切更稳。</p>
     */
    private static List<String> columnsOf(String sql) {
        int start = sql.indexOf('(');
        int end = sql.indexOf(')', start);
        assertTrue(start > 0 && end > start, "解析不到列清单");
        String columns = sql.substring(start + 1, end);
        List<String> result = new ArrayList<>();
        for (String part : columns.split(",")) {
            String name = part.trim();
            if (!name.isEmpty()) {
                result.add(name);
            }
        }
        return result;
    }

    private static int countPlaceholders(String sql) {
        // 只看 VALUES 段之后，避免把 CAST(? AS jsonb) 之外的列名误算进来
        int valuesAt = sql.indexOf("VALUES");
        Matcher matcher = Pattern.compile("\\?").matcher(sql.substring(valuesAt));
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}
