package com.orgauth.assign.app;

import com.orgauth.assign.infra.AuthzSnapshotBackfillClient;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 调岗编排：先提交 assign 事务，再同步回填 authz 快照。
 *
 * <p>这个方法<b>刻意不加 {@code @Transactional}</b>：
 * <ol>
 *   <li>assign 的旧任职闭合 + 新任职插入 + 审计必须原子 —— 由
 *       {@link PersonAppService#transfer} 自己的事务保证；</li>
 *   <li>authz 回填要读已提交的新任职，只能在那个事务提交后调用；若包在同一个事务里，
 *       回填会读到旧快照，出现"接口返回成功、{@code /check} 仍是旧结果"的假成功。</li>
 * </ol>
 * ArchUnit A4 只约束事务注解落在 app 层，这里不标注不代表没有事务边界——
 * 边界在 {@link PersonAppService#transfer} 上，且调用穿过 Spring 代理，提交先于回填。</p>
 */
@Service
public class PersonTransferAppService {

    private static final Logger log = LoggerFactory.getLogger(PersonTransferAppService.class);

    private final PersonAppService personAppService;
    private final AuthzSnapshotBackfillClient backfillClient;
    private final AuditTrail auditTrail;

    public PersonTransferAppService(PersonAppService personAppService,
                                    AuthzSnapshotBackfillClient backfillClient,
                                    AuditTrail auditTrail) {
        this.personAppService = personAppService;
        this.backfillClient = backfillClient;
        this.auditTrail = auditTrail;
    }

    public PersonTransferView transfer(String partyId, String targetOrgUnitId, String positionId,
                                       Instant effectiveDate, boolean keepOldAssignment) {
        String tenantId = TenantContext.require();
        // 返回时 assign 事务已提交（PersonAppService.transfer 是 @Transactional 代理调用）。
        PersonTransferView result = personAppService.transfer(
                partyId, targetOrgUnitId, positionId, effectiveDate, keepOldAssignment);
        boolean synced = backfillClient.backfill(tenantId);
        if (!synced) {
            // 调岗数据已经提交，不能因为同步失败回滚；但要把“判定快照仍可能滞后”留痕，
            // 否则运维只能看到一条成功的 PERSON_TRANSFER，误以为 /check 已切换。
            try {
                auditTrail.record("PERSON_TRANSFER_SYNC_FAILED", "PARTY", partyId, null, null,
                        AuditTrail.diff("assignment_id", result.toAssignmentId(),
                                "reason", "authz_snapshot_backfill_failed"));
            } catch (Exception e) {
                log.warn("PERSON_TRANSFER_SYNC_FAILED 审计写入失败 party={}：{}", partyId, e.toString());
            }
        }
        return result.withAuthzSnapshotSynced(synced);
    }
}
