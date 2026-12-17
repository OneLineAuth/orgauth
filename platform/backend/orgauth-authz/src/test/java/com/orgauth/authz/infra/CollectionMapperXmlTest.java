package com.orgauth.authz.infra;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P0-2 回归护栏（性能基线 §4.4）：
 * 集合判定只能 SUM 预聚合计数表，不得再扫描成员快照（泛化计划会退化为 1 万次索引扫描）。
 */
class CollectionMapperXmlTest {

    private static Document mapperXml;

    @BeforeAll
    static void loadMapperXml() throws Exception {
        try (InputStream in = CollectionMapperXmlTest.class
                .getResourceAsStream("/mapper/CollectionMapper.xml")) {
            assertThat(in)
                    .as("mapper/CollectionMapper.xml 必须在测试 classpath 上")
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
    @DisplayName("P0-2 判定计数只读 V29 预聚合表，且不扫描成员/路径快照")
    void judgementCountOnlyReadsAggregateTables() {
        String sql = sqlOf("sumVisibleUnitCounts");

        assertThat(sql)
                .as("必须按可见单元 SUM 预聚合计数")
                .contains("SUM(c.member_count)")
                .contains("orgauth_authz.collection_view_unit_count")
                .contains("orgauth_authz.collection_unit_count")
                .contains("c.isolation_unit_id IN")
                .as("判定路径不得扫描成员快照表")
                .doesNotContain("authz_collection_member_snapshot")
                .as("判定路径不得再读路径快照（视图过滤已物化）")
                .doesNotContain("authz_org_path_snapshot")
                .doesNotContain("EXISTS");
    }

    @Test
    @DisplayName("P0-2 物化同事务生成按单元 / 按视图×单元两种预聚合")
    void materializationWritesBothAggregates() {
        String unit = sqlOf("insertUnitCounts");
        String view = sqlOf("insertViewUnitCounts");

        assertThat(unit)
                .contains("INSERT INTO orgauth_authz.collection_unit_count")
                .contains("GROUP BY")
                .contains("ON CONFLICT (tenant_id, collection_id, collection_version, isolation_unit_id)");
        assertThat(view)
                .contains("INSERT INTO orgauth_authz.collection_view_unit_count")
                .contains("orgauth_authz.authz_org_path_snapshot")
                .contains("ON CONFLICT (tenant_id, collection_id, collection_version, view_id, isolation_unit_id)");
    }

    private static String sqlOf(String id) {
        NodeList nodes = mapperXml.getElementsByTagName("*");
        for (int i = 0; i < nodes.getLength(); i++) {
            org.w3c.dom.Element element = (org.w3c.dom.Element) nodes.item(i);
            if (id.equals(element.getAttribute("id"))) {
                return element.getTextContent().replaceAll("\\s+", " ").trim();
            }
        }
        throw new AssertionError("mapper 中找不到语句：" + id);
    }

    @SuppressWarnings("unused")
    private static List<String> ids() {
        List<String> ids = new ArrayList<>();
        NodeList nodes = mapperXml.getElementsByTagName("*");
        for (int i = 0; i < nodes.getLength(); i++) {
            ids.add(((org.w3c.dom.Element) nodes.item(i)).getAttribute("id"));
        }
        return ids;
    }
}
