package com.orgauth.common.temporal;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 列可变性策略：把《DDL 冻结包 §3 列可变性矩阵》翻译成运行期可查的规则。
 *
 * <p>为什么规则要"配置化 + 代码兜底"两层：
 * 冻结包里 10 张时态表各有自己的不可变列，硬编码成 Java 常量会让每次加表都要改内核代码；
 * 但完全依赖 yml 又会出现"某个服务忘了配 table → 守卫形同虚设"的 fail-open。
 * 这里的折中：{@link TemporalProperties} 从 yml 读，加载后由 {@link TemporalProperties#toPolicy()}
 * 构建本类；外层再对"内核已知表"做非空校验（TODO：启动自检，见 README 未实现清单）。
 *
 * <p>两个集合的语义区别（容易混，必须分清）：
 * <ul>
 *   <li><b>immutableColumns</b>：跨版本都不能变（org_unit_id / org_code / tenant_id）。
 *       任何 actor 改它都拒绝 —— 改编码等于换实体，不是"新版本"。</li>
 *   <li><b>systemOnlyColumns</b>：业务不可写，但变更工单执行器/系统 Job 可以写
 *       （lifecycle_status / legal_entity_id / org_nature）。</li>
 * </ul>
 * 时态四字段不在这两个集合里：它们由 {@link AbstractTemporalRepository} 强制重塑，
 * 不参与"新旧行比对"，否则正常的新版本插入会被误判为改 valid_from。
 */
public final class TemporalColumnPolicy {

    private static final Set<String> EMPTY = Set.of();

    private final Map<String, TableRule> tables;

    private TemporalColumnPolicy(Map<String, TableRule> tables) {
        this.tables = Map.copyOf(tables);
    }

    public static TemporalColumnPolicy empty() {
        return new TemporalColumnPolicy(Map.of());
    }

    public static TemporalColumnPolicy of(Map<String, TableRule> tables) {
        return new TemporalColumnPolicy(tables == null ? Map.of() : tables);
    }

    public Set<String> immutableColumns(String table) {
        TableRule rule = tables.get(table);
        // TableRule 的不可变/仅系统可写列以 List 存储（保持配置书写顺序、便于 YAML 绑定），
        // 对外暴露为 Set（判定语义是"是否包含"，不是"顺序"），转换由 immutableSet() 承担。
        return rule == null ? EMPTY : rule.immutableSet();
    }

    public Set<String> systemOnlyColumns(String table) {
        TableRule rule = tables.get(table);
        return rule == null ? EMPTY : rule.systemOnlySet();
    }

    public boolean isKnownTable(String table) {
        return tables.containsKey(table);
    }

    public Set<String> knownTables() {
        return tables.keySet();
    }

    /**
     * 一张表的规则。
     *
     * @param immutableColumns   永不可变列（跨版本）
     * @param systemOnlyColumns  仅系统可写列
     */
    public record TableRule(List<String> immutableColumns, List<String> systemOnlyColumns) {

        public TableRule {
            immutableColumns = immutableColumns == null ? List.of() : List.copyOf(immutableColumns);
            systemOnlyColumns = systemOnlyColumns == null ? List.of() : List.copyOf(systemOnlyColumns);
        }

        public Set<String> immutableSet() {
            return immutableColumns.isEmpty() ? EMPTY : Set.copyOf(immutableColumns);
        }

        public Set<String> systemOnlySet() {
            return systemOnlyColumns.isEmpty() ? EMPTY : Set.copyOf(systemOnlyColumns);
        }
    }

    /** 便于测试与自检：返回不可变视图。 */
    public Map<String, TableRule> tables() {
        return Map.copyOf(new LinkedHashMap<>(tables));
    }
}
