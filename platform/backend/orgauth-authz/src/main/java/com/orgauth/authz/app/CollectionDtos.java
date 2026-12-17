package com.orgauth.authz.app;

import com.fasterxml.jackson.annotation.JsonAnySetter;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code /api/v1/collections} 的请求/响应模型（ADR-016 §8 契约面）。
 *
 * <p><b>wire 名一律 snake_case</b>：服务全局 {@code spring.jackson.property-naming-strategy=SNAKE_CASE}，
 * 这里不写 {@code @JsonProperty}，避免两套写法漂移。</p>
 */
public final class CollectionDtos {

    private CollectionDtos() {
    }

    /**
     * 创建集合：<b>只接受</b> {@code collection_code} / {@code collection_name}。
     *
     * <p>用 {@link JsonAnySetter} 主动捕获未知字段而不是依赖 Jackson 的默认忽略：
     * 默认忽略会让 {@code {"collection_code":"A","type":"BOARD"}} 静默成功，
     * 而 ADR-016 D1 明确禁止 {@code type/kind/category}——「收到就 400」必须在
     * 反序列化层可见，不能只写进文档。</p>
     */
    public static final class CreateRequest {

        private String collectionCode;
        private String collectionName;
        private final Map<String, Object> extraFields = new LinkedHashMap<>();

        public CreateRequest() {
        }

        public String getCollectionCode() {
            return collectionCode;
        }

        public void setCollectionCode(String collectionCode) {
            this.collectionCode = collectionCode;
        }

        public String getCollectionName() {
            return collectionName;
        }

        public void setCollectionName(String collectionName) {
            this.collectionName = collectionName;
        }

        @JsonAnySetter
        public void putUnknownField(String name, Object value) {
            extraFields.put(name, value);
        }

        public Map<String, Object> extraFields() {
            return extraFields;
        }
    }

    /**
     * 显式成员增删：{@code add} 与 {@code remove} 都是 org_unit_id 列表。
     *
     * <p>增删在同一事务内完成：「闭合旧行 + 插新行」，不物理删除（ADR-002 / D7）。</p>
     *
     * <p><b>未知字段必须可见</b>：与 {@link CreateRequest} 相同，用 {@link JsonAnySetter}
     * 捕获未知字段。否则 {@code {"action":"add","org_unit_id":"..."}} 会被 Jackson 静默忽略，
     * 接口返回 {@code OK} 却一个成员都没加——这是最容易误导调用方的假成功。</p>
     */
    public static final class MemberChangeRequest {

        private List<String> add;
        private List<String> remove;
        private final Map<String, Object> extraFields = new LinkedHashMap<>();

        public MemberChangeRequest() {
        }

        public MemberChangeRequest(List<String> add, List<String> remove) {
            this.add = add;
            this.remove = remove;
        }

        public List<String> add() {
            return add;
        }

        public void setAdd(List<String> add) {
            this.add = add;
        }

        public List<String> remove() {
            return remove;
        }

        public void setRemove(List<String> remove) {
            this.remove = remove;
        }

        @JsonAnySetter
        public void putUnknownField(String name, Object value) {
            extraFields.put(name, value);
        }

        public Map<String, Object> extraFields() {
            return extraFields;
        }
    }

    /**
     * 规则定义：只接受两个机制值，其它一律 400。
     *
     * @param ruleType ORG_VIEW_SUBTREE / ORG_VIEW_DEPTH
     * @param depth    仅 ORG_VIEW_DEPTH 必填且 &gt;= 1
     */
    public record RuleRequest(String ruleType, String orgUnitId, String viewId,
                              Integer depth, Map<String, Object> ruleValue) {
    }

    /** 集合列表/创建结果：含 member_count 与 current_version。 */
    public record CollectionView(String collectionId, String collectionCode, String collectionName,
                                 int currentVersion, int memberCount, boolean active) {
    }

    /**
     * 集合详情：列表字段 + 创建时间。
     *
     * <p>控制台详情抽屉只依赖本结构，不再从列表行拼接；不存在时由服务层返回 404。</p>
     */
    public record CollectionDetail(String collectionId, String collectionCode, String collectionName,
                                   int currentVersion, int memberCount, boolean active,
                                   Instant createdAt) {
    }

    /**
     * 展开结果：id 集只在列表侧出现，且<b>已按主体可见单元过滤</b>。
     *
     * @param filteredOutCount 被隔离单元（及视图）过滤掉的成员数，R1 可解释性字段
     * @param empty            展开为空时下游必须当「空结果」而不是「不过滤」
     */
    public record MemberPage(String collectionId, int collectionVersion, int memberCount,
                             int visibleCount, int filteredOutCount,
                             List<String> orgUnitIds, boolean empty,
                             String isolationUnitId, String viewId, String reason,
                             List<MemberItem> members) {

        /**
         * 兼容构造：调用方先拿 id 列表，名称由 API 层补一次（名称来自 org 内部接口，
         * 失败时 members 为 null，前端回落显示编码，绝不因为"名字取不到"让展开失败）。
         */
        public MemberPage(String collectionId, int collectionVersion, int memberCount,
                          int visibleCount, int filteredOutCount,
                          List<String> orgUnitIds, boolean empty,
                          String isolationUnitId, String viewId, String reason) {
            this(collectionId, collectionVersion, memberCount, visibleCount, filteredOutCount,
                    orgUnitIds, empty, isolationUnitId, viewId, reason, null);
        }

        public MemberPage withMembers(List<MemberItem> resolved) {
            return new MemberPage(collectionId, collectionVersion, memberCount, visibleCount,
                    filteredOutCount, orgUnitIds, empty, isolationUnitId, viewId, reason, resolved);
        }
    }

    /**
     * 展开成员的一行：id + 组织名称。
     *
     * <p>名称是"展示信息"，判定只认 {@code org_unit_id}；名称为 null 表示 org 侧没查到
     * （或内部接口不可用），控制台回落显示编码。</p>
     */
    public record MemberItem(String orgUnitId, String orgUnitName) {
    }

    public record MemberChangeResult(String collectionId, int collectionVersion, int memberCount,
                                     int added, int removed, String snapshotStatus) {
    }

    public record RuleResult(String collectionId, String ruleId, int collectionVersion,
                             int memberCount, String snapshotStatus) {
    }

    public record MaterializeResult(String collectionId, int collectionVersion, int memberCount,
                                    String snapshotStatus, List<String> degradedRuleIds) {
    }
}
