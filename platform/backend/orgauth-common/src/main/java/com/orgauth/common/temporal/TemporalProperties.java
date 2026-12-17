package com.orgauth.common.temporal;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 时态内核配置（{@code orgauth.temporal.*}）。
 *
 * <p>为什么用 yml 而不是把矩阵写死成枚举：
 * 冻结包 §3 的矩阵会随 Gate 1（11/26）扩表；写死意味着"每加一张时态表就要发一次 common 版本"，
 * 而 common 是 8 个模块共享的，改动成本被放大 8 倍。配置化的代价是要有自检（见 README 的 TODO），
 * 这个代价是值得的。
 *
 * <p>示例（orgauth-org/src/main/resources/application.yml）：
 * <pre>
 * orgauth:
 *   temporal:
 *     tables:
 *       org_unit:
 *         immutable-columns: [tenant_id, org_unit_id, org_code]
 *         system-only-columns: [lifecycle_status, legal_entity_id, org_nature]
 * </pre>
 */
@ConfigurationProperties(prefix = "orgauth.temporal")
public class TemporalProperties {

    /** 表名 → 列规则。表名用 DDL 里的物理表名（不含 schema）。 */
    private Map<String, TableRule> tables = new LinkedHashMap<>();

    public Map<String, TableRule> getTables() {
        return tables;
    }

    public void setTables(Map<String, TableRule> tables) {
        this.tables = tables == null ? new LinkedHashMap<>() : tables;
    }

    public TemporalColumnPolicy toPolicy() {
        Map<String, TemporalColumnPolicy.TableRule> converted = new LinkedHashMap<>();
        tables.forEach((table, rule) -> converted.put(table,
                new TemporalColumnPolicy.TableRule(rule.getImmutableColumns(), rule.getSystemOnlyColumns())));
        return TemporalColumnPolicy.of(converted);
    }

    public static class TableRule {

        private List<String> immutableColumns = List.of();
        private List<String> systemOnlyColumns = List.of();

        public List<String> getImmutableColumns() {
            return immutableColumns;
        }

        public void setImmutableColumns(List<String> immutableColumns) {
            this.immutableColumns = immutableColumns;
        }

        public List<String> getSystemOnlyColumns() {
            return systemOnlyColumns;
        }

        public void setSystemOnlyColumns(List<String> systemOnlyColumns) {
            this.systemOnlyColumns = systemOnlyColumns;
        }
    }
}
