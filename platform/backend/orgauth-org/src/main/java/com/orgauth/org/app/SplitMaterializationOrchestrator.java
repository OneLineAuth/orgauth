package com.orgauth.org.app;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.AssignMigrationClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * SPLIT 未来生效的物化编排者。
 *
 * <p>链路：短事务认领 → <b>事务外</b>逐目标调 assign → 短事务收尾。
 * 中间失败只释放租约，不改 materialized_at；下一轮 sweep 重试。
 * 已迁人员由 assign 的幂等标记跳过（V13）。</p>
 */
@Service
public class SplitMaterializationOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(SplitMaterializationOrchestrator.class);

    private final SplitMaterializationTx tx;
    private final AssignMigrationClient migrationClient;

    public SplitMaterializationOrchestrator(SplitMaterializationTx tx,
                                            AssignMigrationClient migrationClient) {
        this.tx = tx;
        this.migrationClient = migrationClient;
    }

    /**
     * @return 1 = 本次完成物化；0 = 未认领到 / 方案不可执行 / 迁移失败
     */
    public int materialize(String tenantId, String changeId) {
        SplitMaterializationTx.Claim claim = withTenant(tenantId,
                () -> tx.claim(tenantId, changeId));
        if (claim == null) {
            return 0;
        }
        if (claim.blocked()) {
            return 0;
        }

        // 停机补跑：生效日已过时必须显式允许 assign 按过去日期落 valid_from，
        // 否则到期工单会永远卡在"不允许补迁历史"。
        boolean backdated = LocalDate.parse(claim.effectDate())
                .isBefore(LocalDate.now(ZoneOffset.UTC));

        try {
            for (Map.Entry<String, List<String>> group : claim.groups().entrySet()) {
                List<String> failures = migrationClient.migrate(
                        tenantId, changeId, claim.sourceOrgUnitId(), group.getKey(),
                        claim.effectDate(), group.getValue(), backdated);
                if (!failures.isEmpty()) {
                    withTenant(tenantId, () -> {
                        tx.release(tenantId, changeId,
                                "assign 迁移失败（target=" + group.getKey() + "）："
                                        + String.join("; ", failures));
                        return null;
                    });
                    return 0;
                }
            }
        } catch (Exception e) {
            // 网络/超时：释放租约，交给下一轮重试。已迁人员会在 assign 幂等标记上被跳过。
            withTenant(tenantId, () -> {
                tx.release(tenantId, changeId, "调用 assign 异常：" + e.getMessage());
                return null;
            });
            throw e;
        }

        withTenant(tenantId, () -> {
            tx.success(tenantId, claim);
            return null;
        });
        return 1;
    }

    /**
     * 每次调事务体前都要补 TenantContext：事务体自己会在结束时 clear，
     * 而 RLS 切面在进入下一个 @Transactional 方法体**之前**就要求它存在。
     */
    private <T> T withTenant(String tenantId, java.util.function.Supplier<T> action) {
        TenantContext.set(tenantId);
        try {
            return action.get();
        } finally {
            TenantContext.clear();
        }
    }
}
