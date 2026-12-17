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
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 角色影响预览的 SQL 静态护栏。
 *
 * <p>这些条件漏写不会让编译或启动失败，只会在运行期安静地算错：少一条热行条件会把
 * 已回收的分配算进人数；跨域读会破坏 authz 的 schema 边界；少排除已撤销组织会把
 * 孤儿策略报成 0。因此直接断言 XML 文本。</p>
 */
class RoleImpactMapperXmlTest {

    private static final List<String> QUERIES = List.of(
            "countAssignedPersons",
            "countHotMembershipCarriers",
            "countUnresolvedAssignedCarriers",
            "countScopeOrgNodes",
            "countEffectivePermissions",
            "countOrphanedScopePolicies");

    private static final Pattern PLACEHOLDER =
            Pattern.compile("#\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}");

    private static Document mapperXml;

    @BeforeAll
    static void loadMapperXml() throws Exception {
        try (InputStream in = RoleImpactMapperXmlTest.class
                .getResourceAsStream("/mapper/RoleImpactMapper.xml")) {
            assertThat(in)
                    .as("mapper/RoleImpactMapper.xml 必须在测试 classpath 上")
                    .isNotNull();

            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setValidating(false);
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            mapperXml = factory.newDocumentBuilder().parse(in);
        }
    }

    @Test
    @DisplayName("只读 authz 自有表：全文不得出现 orgauth_assign./orgauth_org. 跨域前缀")
    void noCrossSchemaReferences() {
        NodeList selects = mapperXml.getElementsByTagName("select");
        for (int i = 0; i < selects.getLength(); i++) {
            String sql = normalize(selects.item(i).getTextContent());
            assertThat(sql)
                    .as("影响预览不得跨 schema 读")
                    .doesNotContain("orgauth_assign.")
                    .doesNotContain("orgauth_org.");
        }
    }

    @Test
    @DisplayName("六个查询都带租户与角色条件，且只读不写")
    void allQueriesAreTenantScopedAndReadOnly() {
        for (String id : QUERIES) {
            String sql = sqlOf(id);
            assertThat(sql)
                    .as("%s 必须带租户条件", id)
                    .contains("= #{tenantId}")
                    .contains("= #{roleId}");
            assertThat(sql.toUpperCase())
                    .as("%s 只能 SELECT，不能写库", id)
                    .doesNotContain("INSERT ")
                    .doesNotContain("UPDATE ")
                    .doesNotContain("DELETE ");
        }
    }

    @Test
    @DisplayName("人数：role_assignment 热行 JOIN authz_assignment_snapshot 热行取 party_id 后 DISTINCT")
    void assignedPersonCountUsesAssignmentSnapshot() {
        String sql = sqlOf("countAssignedPersons");

        assertThat(sql)
                .contains("count(DISTINCT a.party_id)")
                .contains("FROM orgauth_authz.role_assignment ra")
                .contains("JOIN orgauth_authz.authz_assignment_snapshot a")
                .contains("a.transaction_to = 'infinity'::timestamptz")
                .contains("a.valid_to = 'infinity'::timestamptz")
                .contains("ra.carrier_type = 'ASSIGNMENT'")
                .contains("ra.transaction_to = 'infinity'::timestamptz")
                .contains("ra.valid_to = 'infinity'::timestamptz");
    }

    @Test
    @DisplayName("ORG_MEMBERSHIP 载体单独计数，用于判定人数是否必须置 null")
    void membershipCarriersAreDetectedWithoutCrossSchemaRead() {
        String sql = sqlOf("countHotMembershipCarriers");

        assertThat(sql)
                .contains("FROM orgauth_authz.role_assignment ra")
                .contains("ra.carrier_type = 'ORG_MEMBERSHIP'")
                .contains("ra.transaction_to = 'infinity'::timestamptz")
                .contains("ra.valid_to = 'infinity'::timestamptz");
    }

    @Test
    @DisplayName("ASSIGNMENT 快照缺口单独计数，用于判定人数是否不完整")
    void unresolvedAssignmentCarriersAreDetected() {
        String sql = sqlOf("countUnresolvedAssignedCarriers");

        assertThat(sql)
                .contains("NOT EXISTS")
                .contains("FROM orgauth_authz.authz_assignment_snapshot a")
                .contains("ra.carrier_type = 'ASSIGNMENT'")
                .contains("a.transaction_to = 'infinity'::timestamptz")
                .contains("a.valid_to = 'infinity'::timestamptz");
    }

    @Test
    @DisplayName("节点数：authz 组织路径快照按 policy 去重后用 ltree 子树计数再求和")
    void scopeNodeCountUsesOwnOrgPathSnapshot() {
        String sql = sqlOf("countScopeOrgNodes");

        assertThat(sql)
                .contains("SELECT DISTINCT sp.policy_id")
                .contains("sp.scope_rule_type = 'ORG_TREE'")
                .contains("count(DISTINCT h.child_id)")
                .contains("sum(policy_nodes.node_count)")
                .contains("orgauth_authz.authz_org_path_snapshot anchor")
                .contains("orgauth_authz.authz_org_path_snapshot h")
                .contains("h.path <@ anchor.path")
                .contains("rsp.transaction_to = 'infinity'::timestamptz")
                .contains("rsp.valid_to = 'infinity'::timestamptz");
    }

    @Test
    @DisplayName("权限数：role_permission 热行")
    void permissionCountUsesHotRolePermissions() {
        String sql = sqlOf("countEffectivePermissions");

        assertThat(sql)
                .contains("FROM orgauth_authz.role_permission rp")
                .contains("rp.transaction_to = 'infinity'::timestamptz")
                .contains("rp.valid_to = 'infinity'::timestamptz");
    }

    @Test
    @DisplayName("孤儿策略：复用现有逻辑——ORG_TREE 锚点不在 authz 组织路径快照当前热行中")
    void orphanedPolicyCountReusesSnapshotDetection() {
        String sql = sqlOf("countOrphanedScopePolicies");

        assertThat(sql)
                .contains("SELECT DISTINCT sp.policy_id")
                .contains("sp.scope_rule_type = 'ORG_TREE'")
                .contains("NOT EXISTS")
                .contains("FROM orgauth_authz.authz_org_path_snapshot h")
                .contains("h.transaction_to = 'infinity'::timestamptz")
                .contains("h.valid_to = 'infinity'::timestamptz")
                .contains("rsp.transaction_to = 'infinity'::timestamptz")
                .contains("rsp.valid_to = 'infinity'::timestamptz");
    }

    @Test
    @DisplayName("每个 #{占位符} 都能在接口 @Param 里找到同名声明")
    void everyPlaceholderHasMatchingParam() {
        NodeList selects = mapperXml.getElementsByTagName("select");
        assertThat(selects.getLength()).isEqualTo(QUERIES.size());

        for (int i = 0; i < selects.getLength(); i++) {
            Element select = (Element) selects.item(i);
            String id = select.getAttribute("id");
            Set<String> placeholders = placeholdersOf(normalize(select.getTextContent()));
            Set<String> declared = declaredParamsOf(id);

            assertThat(declared)
                    .as("%s 的 #{%s} 必须有同名 @Param", id, placeholders)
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

    private static String normalize(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static Set<String> placeholdersOf(String sql) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = PLACEHOLDER.matcher(sql);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    private static Set<String> declaredParamsOf(String statementId) {
        Method method = Arrays.stream(RoleImpactMapper.class.getMethods())
                .filter(m -> m.getName().equals(statementId) && !m.isDefault())
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "RoleImpactMapper 缺少语句 " + statementId + " 对应的方法"));
        Set<String> names = new LinkedHashSet<>();
        for (java.lang.reflect.Parameter p : method.getParameters()) {
            Param param = p.getAnnotation(Param.class);
            if (param != null) {
                names.add(param.value());
            }
        }
        return names;
    }
}
