# OrgAuth Java SDK

## 3.0 迁移指南

- **破坏点**：`row_filters[].op` 新增 `COLLECTION`（`value="<collection_id>@<version>"`）；`CheckResult` 新增 `collection_scope`；未知 op 由"忽略/当 ALL"改为**抛异常**。
- **为什么**：集合是范围来源，不是成员列表。展开必须带主体、由服务端按可见单元过滤；把未知 op 当 ALL 或空集当"不过滤"，会让列表接口整表放行（ADR-016 D6/P4）。
- **旧代码怎么失败**：**编译期不报错**，全部在运行期——`RowFilterExpander.expand()` 遇 `COLLECTION` 抛 `IllegalStateException`、遇未知 op 抛 `IllegalArgumentException`；`RowFilter` 的 `COLLECTION` 值缺 `@version` 在构造时抛 `IllegalArgumentException`。
- **怎么改**：`op=COLLECTION` 不要交给 `RowFilterExpander`，改调 `client.collectionMembers("<id>@<version>", subject)`，拿 `orgUnitIds` / `filtered_out_count` / `empty` / `degraded`。
- **失败语义**：展开失败（网络/404/403）返回空集 + `degraded=true` + reason；空集≠不过滤，下游必须当"范围内为空"落地。
- **计数语义**：`getCollectionScope()` 为 `null` 表示未命中集合或老中心没返回；内部计数缺失同样是 `null`，不是 0。
- **兼容**：`UNDER` 的本地展开、降级快照、熔断、`CheckContext`/`Subject` 入口均不变。

## 2.0 迁移指南

- **删除了什么**：`check(String partyId, String action, String resourceType, String resourceId, Map attrs)`，以及批量项 `CheckItem(partyId, action, resourceType, resourceId, attrs)`；**不保留重载**。
- **换成什么**：`check(Subject subject, String action, ResourceRef resource, CheckContext context)`。
  `Subject{partyId, actingAssignmentId?}`；`ResourceRef{type, id, contextAttributes}`；`CheckContext{asOf?, asKnownAt?, dimension?}`（无时点/维度传 `CheckContext.empty()`）。
- **为什么编译期报错**：v1 以"人"为身份取授权等价于多任职并集、并可跨维度取宽，运行期会静默放大权限；删掉旧签名，让迁移在编译期暴露，而不是在线上给出一个"看起来正常"的结论。
- **wire 名**：`subject.party_id` / `subject.acting_assignment_id` / `context.as_of` / `context.as_known_at` / `context.dimension`（snake_case）；不再发送 `principal` 与 body `tenant_id`。
- **响应新增**：`CheckResult#getSubjectContext()`（`assignment_id` / `legal_entity_id` / `org_unit_id`）、`CheckResult#getDimension()`；老中心缺字段时为 `null`，不臆造。
- **保留能力**：降级快照、熔断、fail-closed、`current_policy_version` 对账、`degraded` 标志、`row_filters` 展开（`TEMPORAL + UNDER` 仍抛错）。
- **迁移后仍需**：检查 `isDegraded()` 并告警；用 `RowFilterExpander` 展开 `row_filters`，不要自己解析 `UNDER`。

## 用法

```java
OrgAuthClient client = new OrgAuthClient("http://orgauth:8080", "T-ACME", Duration.ofMillis(200));

CheckResult result = client.check(
        Subject.actingAs("P-1", "AS-1"),
        "order:delete",
        new ResourceRef("order", "O-1", Map.of("org_id", "OU-A", "legal_entity_id", "LE-1")),
        CheckContext.of(Instant.parse("2026-06-01T00:00:00Z"), null, "LEGAL_ENTITY"));

if (!result.isAllowed()) {
    // DENY；reason 可直接用于排障，但不要把它当错误码
}
if (result.isDegraded()) {
    // 降级判定：读的是本地快照，结果可能与中心不一致
}

// 3.0：op=COLLECTION 的展开（不生成 IN(...)，带版本 + 主体过滤）
for (CheckResult.RowFilter f : result.getRowFilters()) {
    if ("COLLECTION".equals(f.op())) {
        var members = client.collectionMembers(f.value(), Subject.actingAs("P-1", "AS-1"));
        // members.orgUnitIds() / members.filteredOutCount() / members.empty() / members.degraded()
        // 空集 ≠ 不过滤：必须按“范围内为空”落地
    }
}
```

## 设计约束

- 不依赖 Spring，也不依赖任何服务端模块。
- 超时（默认 200ms）→ 降级到本地快照；快照查不到 → DENY（不知道 ≠ 允许）。
- 连续失败 3 次熔断 30s，期间只读快照，避免慢中心拖死业务。
