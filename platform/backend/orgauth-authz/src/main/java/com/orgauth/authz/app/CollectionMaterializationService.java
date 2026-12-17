package com.orgauth.authz.app;

import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRow;
import com.orgauth.authz.infra.CollectionRuleRow;
import com.orgauth.authz.infra.CollectionSnapshotRow;
import com.orgauth.authz.infra.OrgIsolationRow;
import com.orgauth.common.error.CollectionErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.time.ClockProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 集合成员物化（ADR-016 D2 / D7 / D8 / D9）。
 *
 * <p><b>一次物化 = 一个新版本</b>：显式成员 ∪ 规则成员 → 写入
 * {@code authz_collection_member_snapshot} 的新 {@code collection_version}，然后在
 * 同一条 UPDATE 里整体切换 {@code current_version} / {@code member_count}。
 * 判定侧永远只看到一个自洽的版本，不会读到「删了一半」的成员表。</p>
 *
 * <p><b>规则失败是降级，不是回滚</b>：单条规则求值失败 → 该规则贡献 0 成员、
 * 本次版本状态记为 {@code DEGRADED}、旧版本保留且当前版本继续前进。
 * 绝不回退上一版：旧版可能还留着已撤销的成员，回退等于悄悄恢复越权。</p>
 *
 * <p><b>超限写入拒绝</b>：成员数 &gt; 50000 时在写任何快照之前抛
 * {@link CollectionErrorCode#COLLECTION_MEMBER_LIMIT}，绝不截断（§11 P2）。</p>
 */
@Service
public class CollectionMaterializationService {

    private static final Logger log = LoggerFactory.getLogger(CollectionMaterializationService.class);

    /** 与 DDL {@code ck_ac_member_limit} / ADR-016 §11 P2 一致。 */
    static final int MEMBER_LIMIT = 50_000;

    /** 单条 INSERT 的行数：50k 行 × 11 列会超过 PostgreSQL 绑定参数上限，必须分片。 */
    private static final int INSERT_CHUNK = 500;

    private final CollectionMapper mapper;
    private final CollectionRuleEvaluator ruleEvaluator;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;

    public CollectionMaterializationService(CollectionMapper mapper,
                                            CollectionRuleEvaluator ruleEvaluator,
                                            IdGenerator idGenerator,
                                            ClockProvider clock) {
        this.mapper = mapper;
        this.ruleEvaluator = ruleEvaluator;
        this.idGenerator = idGenerator;
        this.clock = clock;
    }

    @Transactional
    public Result materialize(String tenantId, String collectionId) {
        CollectionRow collection = mapper.selectCollectionForUpdate(tenantId, collectionId);
        if (collection == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "集合不存在：" + collectionId);
        }
        if (!collection.isActive()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "集合已停用，不生成新版本：" + collection.getCollectionCode());
        }

        Instant now = clock.now();
        LinkedHashMap<String, MemberSource> members = new LinkedHashMap<>();

        // ① 显式成员：source_kind = EXPLICIT
        List<String> explicit = mapper.selectCurrentExplicitOrgUnitIds(tenantId, collectionId);
        if (explicit != null) {
            for (String orgUnitId : explicit) {
                if (orgUnitId != null && !orgUnitId.isBlank()) {
                    members.put(orgUnitId, new MemberSource("EXPLICIT", null));
                }
            }
        }

        // ② 规则成员：source_kind = RULE；与显式成员同时命中记 BOTH（并集去重，可回溯）
        List<String> degradedRuleIds = new ArrayList<>();
        List<CollectionRuleRow> rules = mapper.selectCurrentRules(tenantId, collectionId);
        if (rules != null) {
            for (CollectionRuleRow rule : rules) {
                try {
                    List<String> ruleMembers = ruleEvaluator.evaluate(tenantId, rule, now);
                    for (String orgUnitId : ruleMembers) {
                        if (orgUnitId == null || orgUnitId.isBlank()) {
                            continue;
                        }
                        MemberSource existing = members.get(orgUnitId);
                        if (existing == null) {
                            members.put(orgUnitId, new MemberSource("RULE", rule.getRuleId()));
                        } else if ("EXPLICIT".equals(existing.sourceKind)) {
                            existing.sourceKind = "BOTH";
                            existing.ruleId = rule.getRuleId();
                        }
                        // 已是 RULE/BOTH：并集去重后保持原来源即可
                    }
                } catch (RuntimeException e) {
                    // D9：该规则贡献 0 成员，版本标 DEGRADED，绝不回退上一版。
                    degradedRuleIds.add(rule.getRuleId());
                    log.warn("集合 {} 规则 {} 求值失败：贡献 0 成员并标记 DEGRADED（不回退上一版）：{}",
                            collectionId, rule.getRuleId(), e.toString());
                }
            }
        }

        // ③ 上限检查必须在任何 INSERT 之前：超限 = 写入拒绝，不是截断
        if (members.size() > MEMBER_LIMIT) {
            throw BizException.withData(CollectionErrorCode.COLLECTION_MEMBER_LIMIT,
                    "集合成员数 " + members.size() + " 超过上限 " + MEMBER_LIMIT + "，拒绝写入（不截断）",
                    Map.of("member_count", members.size(), "limit", MEMBER_LIMIT));
        }

        int newVersion = collection.getCurrentVersion() + 1;
        List<CollectionSnapshotRow> rows = buildRows(tenantId, collectionId, newVersion, members, now);

        if (!rows.isEmpty()) {
            // 隔离单元：从 authz_org_isolation_snapshot 冗余写入，物化后过滤/计数只走索引
            Map<String, String> isolation = loadIsolationUnits(tenantId, new ArrayList<>(members.keySet()));
            for (CollectionSnapshotRow row : rows) {
                String unitId = isolation.get(row.getOrgUnitId());
                if (unitId == null || unitId.isBlank()) {
                    // 没有隔离单元的成员会让过滤条件失效（fail-open 风险），整版拒绝
                    throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                            "组织 " + row.getOrgUnitId() + " 无法解析隔离单元，拒绝物化（不写半版）");
                }
                row.setIsolationUnitId(unitId);
            }
            for (int from = 0; from < rows.size(); from += INSERT_CHUNK) {
                int to = Math.min(from + INSERT_CHUNK, rows.size());
                mapper.insertSnapshotRows(new ArrayList<>(rows.subList(from, to)));
            }

            // V29/P0-2：同一事务内生成判定用预聚合计数（按单元 + 按视图×单元）。
            // 判定侧只 SUM 这两张表，不再扫描成员快照；视图关系冻结在本版本物化时点。
            mapper.insertUnitCounts(tenantId, collectionId, newVersion, now);
            mapper.insertViewUnitCounts(tenantId, collectionId, newVersion, now);
        }

        // ④ 整体切换：版本 + 计数在一条 UPDATE 内落地（不半更新）
        int updated = mapper.updateCollectionSwitch(tenantId, collectionId,
                collection.getCurrentVersion(), newVersion, rows.size(), ActorContext.current(), now);
        if (updated == 0) {
            throw new BizException(KernelErrorCode.TEMPORAL_CONFLICT,
                    "集合版本已被并发物化，请重试：" + collectionId);
        }

        String status = degradedRuleIds.isEmpty() ? "OK" : "DEGRADED";
        return new Result(collectionId, newVersion, rows.size(), status, List.copyOf(degradedRuleIds));
    }

    private List<CollectionSnapshotRow> buildRows(String tenantId, String collectionId, int version,
                                                  LinkedHashMap<String, MemberSource> members,
                                                  Instant now) {
        List<CollectionSnapshotRow> rows = new ArrayList<>(members.size());
        for (Map.Entry<String, MemberSource> entry : members.entrySet()) {
            CollectionSnapshotRow row = new CollectionSnapshotRow();
            row.setTenantId(tenantId);
            row.setCollectionId(collectionId);
            row.setCollectionVersion(version);
            row.setOrgUnitId(entry.getKey());
            row.setSourceKind(entry.getValue().sourceKind);
            row.setRuleId(entry.getValue().ruleId);
            row.setValidFrom(now);
            row.setBuiltAt(now);
            // source_message_id：outbox 事件在 app 层写入，避免物化层反向依赖 outbox
            row.setSourceMessageId(null);
            rows.add(row);
        }
        return rows;
    }

    private Map<String, String> loadIsolationUnits(String tenantId, List<String> orgUnitIds) {
        List<OrgIsolationRow> found = mapper.selectOrgIsolationUnits(tenantId, orgUnitIds);
        Map<String, String> result = new LinkedHashMap<>();
        if (found != null) {
            for (OrgIsolationRow row : found) {
                result.put(row.getOrgUnitId(), row.getIsolationUnitId());
            }
        }
        return result;
    }

    /** 物化结果：{@code snapshotStatus} 为 OK / DEGRADED（表无状态列，事件 payload 携带同一值）。 */
    public record Result(String collectionId, int collectionVersion, int memberCount,
                         String snapshotStatus, List<String> degradedRuleIds) {
    }

    private static final class MemberSource {
        private String sourceKind;
        private String ruleId;

        private MemberSource(String sourceKind, String ruleId) {
            this.sourceKind = sourceKind;
            this.ruleId = ruleId;
        }
    }
}
