package com.orgauth.org;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mapper XML 的时态谓词一致性测试。
 *
 * <p><b>为什么需要这个测试：</b>
 * 时态谓词在项目里有两处表达：{@code TemporalSqlBuilder}（Java）与 Mapper XML（SQL）。
 * MyBatis 的 {@code <sql>} 片段无法在运行期由 Java 生成，所以这份重复是无法消除的。
 * 唯一能防止"两边漂移"的办法，就是把 XML 当作文本断言：
 * 比较符号、哨兵值、租户条件、UPDATE 列白名单，全部钉死。
 *
 * <p>这类测试跑得极快（不启容器），因此可以放在每次提交的必跑集合里。
 * 它拦住的典型事故：有人把 {@code valid_to >} 改成 {@code >=}，
 * 于是"6/1-7/1 的版本"在 7/1 当天仍然有效，与 7/1 生效的新版本同时命中 → 一天出现两条当前行。
 */
class OrgUnitTemporalSqlTest {

    private static String normalizedMapperXml() throws IOException {
        try (InputStream in = OrgUnitTemporalSqlTest.class.getClassLoader()
                .getResourceAsStream("mapper/OrgUnitMapper.xml")) {
            assertThat(in).as("mapper/OrgUnitMapper.xml 必须存在").isNotNull();
            String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            // 规整空白，避免格式化差异导致断言脆弱
            return xml.replaceAll("\\s+", " ");
        }
    }

    @Test
    @DisplayName("三个查询分支都必须是闭开区间，且当前态锚定 infinity")
    void predicatesAreHalfOpen() throws IOException {
        String xml = normalizedMapperXml();

        assertThat(xml).contains("valid_from &lt;= #{query.asOf}");
        assertThat(xml).contains("valid_to &gt; #{query.asOf}");
        assertThat(xml).contains("valid_from &lt;= #{query.now}");
        assertThat(xml).contains("valid_to &gt; #{query.now}");

        // 审计举证分支：tx 轴也要闭开
        assertThat(xml).contains("transaction_from &lt;= #{query.asKnownAt}");
        assertThat(xml).contains("transaction_to &gt; #{query.asKnownAt}");

        // 出现 >= 或 <= 形式的右端点 = 区间重叠，必须失败
        assertThat(xml).doesNotContain("valid_to &gt;=");
        assertThat(xml).doesNotContain("valid_from &gt;=");
        assertThat(xml).doesNotContain("valid_to &lt;=");
        assertThat(xml).doesNotContain("transaction_to &gt;=");
    }

    @Test
    @DisplayName("哨兵值统一为 'infinity'，不得出现 9999-12-31")
    void infinitySentinelOnly() throws IOException {
        String xml = normalizedMapperXml();

        assertThat(xml).doesNotContain("9999-12-31");
        assertThat(xml.split("transaction_to = 'infinity'", -1).length - 1).isGreaterThanOrEqualTo(3);
    }

    @Test
    @DisplayName("每条 SELECT 都必须带 tenant_id（G7 门禁）")
    void everySelectCarriesTenant() throws IOException {
        String xml = normalizedMapperXml();
        // countByCode / selectOne / selectByParent 三条 SELECT
        assertThat(xml.split("tenant_id = #\\{tenantId\\}", -1).length - 1).isGreaterThanOrEqualTo(3);
    }

    @Test
    @DisplayName("唯一的 UPDATE 只改闭合列，不得出现业务列")
    void onlyClosureUpdateAllowed() throws IOException {
        String xml = normalizedMapperXml();

        assertThat(xml).contains("<update id=\"casCloseCurrent\">");
        // 全文件只允许一条 UPDATE
        assertThat(xml.split("<update", -1).length - 1).isEqualTo(1);

        int updateStart = xml.indexOf("<update id=\"casCloseCurrent\">");
        int updateEnd = xml.indexOf("</update>", updateStart);
        String updateBody = xml.substring(updateStart, updateEnd);

        assertThat(updateBody).contains("valid_to");
        assertThat(updateBody).contains("transaction_to");
        assertThat(updateBody).contains("record_status   = 'SUPERSEDED'".replaceAll("\\s+", " "));
        assertThat(updateBody).contains("transaction_to = 'infinity'");

        // 业务列出现在 UPDATE 里 = 原地改 = 数据事故
        assertThat(updateBody).doesNotContain("org_name");
        assertThat(updateBody).doesNotContain("org_code");
        assertThat(updateBody).doesNotContain("org_nature");
        assertThat(updateBody).doesNotContain("lifecycle_status");
        assertThat(updateBody).doesNotContain("ext ");
    }

    @Test
    @DisplayName("不得出现 DELETE 语句（CI 门禁 G6）")
    void noDeleteStatement() throws IOException {
        String xml = normalizedMapperXml().toUpperCase();
        assertThat(xml).doesNotContain("DELETE FROM");
        assertThat(xml).doesNotContain("TRUNCATE");
    }
}
