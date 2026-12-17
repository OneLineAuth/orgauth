package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Param;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 决议 S3 的回归护栏：org 层级快照的双时态轴必须各就各位。
 *
 * <p>为什么要在 XML 层面做静态断言：这四处缺陷（一处漏写 valid 轴、三处把 valid 轴误绑
 * {@code asKnownAt}）都不会让编译或启动报错，只会在历史回放时安静地给出错误的数据范围——
 * 属于"跑得通但是错的"，只有断言 SQL 文本与 {@code @Param} 名才能拦住。</p>
 *
 * <p>不连数据库：MyBatis 的占位符名必须与接口 {@code @Param} 名逐一对应，
 * 这个对应关系是绑定期才暴露的（{@code BindingException: Parameter 'asOf' not found}），
 * 所以第二组用例把"XML 里出现的每个 {@code #{x}}"都与接口注解对账。</p>
 */
class AuthzQueryMapperXmlTest {

    /** 四处待修的时态查询：selectOrgPath（/check 主路径）+ 两张子树查询 + 组织边快照。 */
    private static final List<String> TEMPORAL_QUERIES = List.of(
            "selectOrgPath", "selectSubtreeOrgIds", "selectAllOrgIds", "selectOrgEdges");

    private static final Pattern PLACEHOLDER =
            Pattern.compile("#\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}");

    private static Document mapperXml;

    @BeforeAll
    static void loadMapperXml() throws Exception {
        try (InputStream in = AuthzQueryMapperXmlTest.class
                .getResourceAsStream("/mapper/AuthzQueryMapper.xml")) {
            assertThat(in)
                    .as("mapper/AuthzQueryMapper.xml 必须在测试 classpath 上（src/main/resources）")
                    .isNotNull();

            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setValidating(false);
            factory.setNamespaceAware(false);
            // DTD 指向 mybatis.org，测试里绝不能真的发网络请求（CI 无外网会直接挂）
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            mapperXml = factory.newDocumentBuilder().parse(in);
        }
    }

    @Test
    @DisplayName("四处时态查询：valid 轴绑 asOf，transaction 轴仍绑 asKnownAt")
    void validAxisUsesAsOf() {
        for (String id : TEMPORAL_QUERIES) {
            String sql = sqlOf(id);

            assertThat(sql)
                    .as("%s 的 valid 轴必须用 asOf 取业务时点", id)
                    .contains("h.valid_from <= #{asOf}")
                    .contains("h.valid_to > #{asOf}")
                    // 误绑 asKnownAt 就是 S3 的原缺陷：认知时点一漂，可见范围跟着漂
                    .doesNotContain("h.valid_from <= #{asKnownAt}")
                    .doesNotContain("h.valid_to > #{asKnownAt}")
                    // 修 valid 轴不能顺手把 transaction 轴也改掉，那是另一种误绑
                    .contains("h.transaction_from <= #{asKnownAt}")
                    .contains("h.transaction_to > #{asKnownAt}");
        }
    }

    @Test
    @DisplayName("selectOrgPath 必须同时具备 transaction 与 valid 两条轴（原缺陷：只有前者）")
    void selectOrgPathHasBothAxes() {
        String sql = sqlOf("selectOrgPath");

        assertThat(sql)
                .contains("h.transaction_from <= #{asKnownAt}")
                .contains("h.valid_from <= #{asOf}")
                .contains("h.valid_to > #{asOf}");
        assertThat(countOf(sql, "h.valid_from"))
                .as("valid 轴的上下界各出现一次")
                .isEqualTo(1);
        assertThat(countOf(sql, "h.valid_to")).isEqualTo(1);
    }

    @Test
    @DisplayName("ADR-019：岗位源的五段联接链与 ASSIGNMENT 源除载体谓词外逐字一致")
    void positionSourceJoinChainMatchesAssignmentSource() {
        String expected = normalize(sqlElementOf("grantJoins"));
        String positionSql = sqlOf("selectPositionGrantsByAssignment");
        String positionChain = normalize(positionSql.substring(
                positionSql.indexOf("FROM "), positionSql.indexOf(" WHERE ")));

        assertThat(eraseCarrierPredicate(positionChain))
                .as("岗位源必须复用同一套 role/role_permission/permission/scope 联接与双时态轴")
                .isEqualTo(eraseCarrierPredicate(expected));

        String raw = sqlOf("selectPositionGrantsByAssignment");
        assertThat(raw)
                .contains("ra.carrier_type = 'POSITION'")
                .contains("ra.carrier_id = #{positionId}")
                .as("防御：会话任职确实挂在该岗位")
                .contains("a.position_id = #{positionId}");
        assertThat(normalize(sqlElementOf("grantJoins")))
                .as("存量 ASSIGNMENT SQL 的载体谓词逐字不动")
                .contains("ra.carrier_type = 'ASSIGNMENT'")
                .contains("ra.carrier_id = a.assignment_id");
    }

    /** 抹掉两处本应不同的载体谓词；其余每一行都必须相同。 */
    private static String eraseCarrierPredicate(String sql) {
        return sql
                .replace("ra.carrier_type = 'ASSIGNMENT'", "ra.carrier_type = ?")
                .replace("ra.carrier_type = 'POSITION'", "ra.carrier_type = ?")
                .replace("ra.carrier_id = a.assignment_id", "ra.carrier_id = ?")
                .replace("ra.carrier_id = #{positionId}", "ra.carrier_id = ?");
    }

    /** 取任意具名 XML 元素的正文（用于 {@code <sql id="grantJoins">}）。 */
    private static String sqlElementOf(String id) {
        NodeList sqls = mapperXml.getElementsByTagName("sql");
        for (int i = 0; i < sqls.getLength(); i++) {
            Element sql = (Element) sqls.item(i);
            if (id.equals(sql.getAttribute("id"))) {
                return sql.getTextContent();
            }
        }
        throw new AssertionError("mapper 中找不到 sql id=" + id);
    }

    @Test
    @DisplayName("每个 #{占位符} 都能在接口 @Param 里找到同名声明")
    void everyPlaceholderHasMatchingParam() {
        NodeList selects = mapperXml.getElementsByTagName("select");
        assertThat(selects.getLength()).as("mapper 里至少有一条 select").isPositive();

        for (int i = 0; i < selects.getLength(); i++) {
            Element select = (Element) selects.item(i);
            String id = select.getAttribute("id");
            Set<String> placeholders = placeholdersOf(normalize(select.getTextContent()));
            Set<String> declared = declaredParamsOf(id);

            assertThat(declared)
                    .as("%s 的 #{%s} 必须有同名 @Param，否则运行期抛 Parameter not found",
                            id, placeholders)
                    .containsAll(placeholders);
        }
    }

    private static String sqlOf(String id) {
        NodeList selects = mapperXml.getElementsByTagName("select");
        for (int i = 0; i < selects.getLength(); i++) {
            Element select = (Element) selects.item(i);
            if (id.equals(select.getAttribute("id"))) {
                return normalize(select.getTextContent());
            }
        }
        throw new AssertionError("mapper 中找不到 select id=" + id);
    }

    /** 折叠空白：XML 里的换行与缩进不该影响断言，但 SQL 内的空白语义保持不变。 */
    private static String normalize(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static int countOf(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    private static Set<String> placeholdersOf(String sql) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = PLACEHOLDER.matcher(sql);
        while (m.find()) {
            names.add(m.group(1));
        }
        assertThat(names).as("SQL 里应当有占位符").isNotEmpty();
        return names;
    }

    private static Set<String> declaredParamsOf(String statementId) {
        Method method = Arrays.stream(AuthzQueryMapper.class.getMethods())
                .filter(m -> m.getName().equals(statementId) && !m.isDefault())
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "AuthzQueryMapper 缺少语句 " + statementId + " 对应的方法"));
        List<String> names = new ArrayList<>();
        for (java.lang.reflect.Parameter p : method.getParameters()) {
            Param param = p.getAnnotation(Param.class);
            if (param != null) {
                names.add(param.value());
            }
        }
        return new LinkedHashSet<>(names);
    }
}
