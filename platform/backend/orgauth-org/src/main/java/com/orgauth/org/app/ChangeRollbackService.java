package com.orgauth.org.app;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.ChangeEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 生成回滚工单（契约 v1.0 §12）。
 *
 * <p><b>为什么回滚必须是新工单</b>：原工单已经 {@code EFFECTIVE}，把它改成 {@code ROLLED_BACK}
 * 会抹掉"它曾经生效过"这段事实——审计问"12 月 1 日到 12 月 5 日这次合并是否生效过"就答不上来。
 * 回滚作为新工单，通过 {@code parent_change_id} 指向原工单，两段历史都在。</p>
 *
 * <p><b>反向映射在这里落库，不在执行时算</b>：执行时再算会依赖"原工单的映射没被改过"这个假设，
 * 而映射是历史事实，应该在生成回滚单的当下就固化下来。</p>
 */
@Service
public class ChangeRollbackService {

    private final ChangeEventMapper mapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ChangeExecutionLogWriter logWriter;
    private final com.orgauth.common.audit.AuditTrail auditTrail;

    public ChangeRollbackService(ChangeEventMapper mapper, IdGenerator idGenerator, ClockProvider clock,
                                 ChangeExecutionLogWriter logWriter,
                                 com.orgauth.common.audit.AuditTrail auditTrail) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.logWriter = logWriter;
        this.auditTrail = auditTrail;
    }

    @Transactional
    public ChangeDtos.SubmitResult createRollback(String originalChangeId, String effectDate) {
        String tenantId = TenantContext.require();

        Map<String, Object> original = mapper.selectChange(tenantId, originalChangeId);
        if (original == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND, "原变更不存在：" + originalChangeId);
        }
        String originalStatus = str(original, "status");
        if (!"EFFECTIVE".equals(originalStatus)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "只有 EFFECTIVE 的变更才能回滚，当前为 " + originalStatus);
        }
        String originalType = str(original, "changeType");
        String originalTarget = str(original, "targetOrgUnitId");
        if (!"MERGE".equals(originalType) && !"DISSOLVE".equals(originalType)
                && !"MOVE".equals(originalType) && !"LEVEL_CHANGE".equals(originalType)
                && !"SPLIT".equals(originalType)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "回滚暂只支持 MERGE / DISSOLVE / MOVE / LEVEL_CHANGE / SPLIT，当前为 " + originalType);
        }

        // 任何类型的回滚都必须等原工单真正落库（materialized_at 非空）。
        // 未来生效的工单在执行时只定状态、数据还没动；此时生成回滚单，
        // 会把"从未发生过的事"当成已发生来处理（SPLIT/MERGE 会误迁人，MOVE 会原地打转）。
        if (mapper.selectMaterializedAt(tenantId, originalChangeId) == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "该变更尚未物化（materialized_at 为空），不能回滚；请等生效日物化后再操作");
        }

        List<Map<String, Object>> mappings = mapper.selectOrgMappings(tenantId, originalChangeId);
        if (("MERGE".equals(originalType) || "MOVE".equals(originalType)
                || "LEVEL_CHANGE".equals(originalType) || "SPLIT".equals(originalType))
                && mappings.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "原变更没有源→目标映射，无法生成回滚：" + originalChangeId);
        }

        LocalDate effect = (effectDate == null || effectDate.isBlank())
                ? LocalDate.now()
                : LocalDate.parse(effectDate);
        Instant now = clock.now();
        String operatorId = ActorContext.current();
        String rollbackId = idGenerator.nextId();

        // 载体部门：合并回滚取原第一个源部门；撤销回滚就是被撤销的那个部门本身
        String carrier = "MERGE".equals(originalType) ? str(mappings.get(0), "sourceId") : originalTarget;
        // 单号规则与提交接口保持**完全一致**（CHG-yyyyMMdd-末6位）：
        // 曾经这里用 "RB-" 前缀，同一个系统里出现两种单号格式，
        // 检索、对账、外部回写都要写两套规则。已统一。
        String tail = rollbackId.length() <= 6 ? rollbackId : rollbackId.substring(rollbackId.length() - 6);
        String changeNo = "CHG-" + effect.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"))
                + "-" + tail;

        mapper.insertRollbackChange(rollbackId, tenantId, changeNo, carrier, effect,
                originalChangeId, operatorId, now);

        // 反向映射：原 (source→target) 变成 (target→source)。
        // DISSOLVE 没有映射 —— 它不涉及"谁并到谁"，回滚只是把部门重新开启，
        // 执行器会走"无映射 → 直接 reopen(载体部门)"这条分支。
        for (Map<String, Object> mapping : mappings) {
            mapper.insertMapping(idGenerator.nextId(), tenantId, rollbackId, "ORG",
                    str(mapping, "targetId"), str(mapping, "sourceId"), operatorId, now);
        }

        logWriter.info(tenantId, rollbackId, "ROLLBACK_CREATED", "已生成回滚工单（待确认）",
                Map.of("original_change_id", originalChangeId,
                        "original_change_type", String.valueOf(originalType)));
        auditTrail.record("CHANGE_ROLLBACK_CREATE", "ORG_CHANGE", rollbackId, null, null,
                com.orgauth.common.audit.AuditTrail.diff(
                        "original_change_id", originalChangeId,
                        "original_change_type", String.valueOf(originalType)));

        return new ChangeDtos.SubmitResult(rollbackId, changeNo, "PENDING");
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v == null ? null : String.valueOf(v);
    }
}
