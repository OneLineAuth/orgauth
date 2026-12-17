package com.orgauth.common.temporal;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.error.ErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 时态写入模板：把"先闭合旧行、再插入新行"的顺序固化下来，子类只提供三条 SQL。
 *
 * <p><b>关键设计决策 1：区分"业务时间切分"与"认识时间纠正"。</b>
 * 这是本类最重要的一段逻辑（{@link #closeCurrent}）：
 * <ul>
 *   <li>若 {@code effectiveFrom > current.valid_from} → 旧行 {@code valid_to = effectiveFrom}，
 *       即业务上"旧版本到这一刻为止"。这是常规调岗/改名。</li>
 *   <li>若 {@code effectiveFrom <= current.valid_from} → 旧行 valid_to **保持不变**，只闭合 tx 轴。
 *       典型场景是"计划态翻转"（PLANNED 行到了生效日，插入 ACTIVE 行，两行 valid_from 相同）
 *       和"事后更正"（发现 6/1 的录入错了，6/20 更正，valid_from 仍是 6/1）。
 *       如果此时仍按 effectiveFrom 切分 valid 轴，会得到 valid_from = valid_to 的空区间，
 *       直接违反 ck_valid_range 约束 —— 这是双时态实现里最常见的 off-by-one 崩溃点。</li>
 * </ul>
 *
 * <p><b>关键设计决策 2：用 CAS 闭合，不用 SELECT ... FOR UPDATE。</b>
 * 闭合语句带 {@code WHERE transaction_to = 'infinity' AND version_no = ?}，
 * 受影响行数 != 1 即抛冲突。理由：
 * <ul>
 *   <li>FOR UPDATE 在长事务里持有行锁，会把"打开组织树"这类慢操作变成锁等待源；</li>
 *   <li>CAS 只在 UPDATE 瞬间持锁，且天然覆盖"两个请求同时点提交"的竞态；</li>
 *   <li>并发重复闭合的兜底还有一道：PG 的部分唯一索引 / GiST 排他约束（Gate 1 建），
 *       应用层 CAS 只是把错误提前成可读的业务码。</li>
 * </ul>
 *
 * <p><b>关键设计决策 3：insert 与 closeAndInsert 都在事务内由 app 层调用。</b>
 * 本类不标注 @Transactional（ArchUnit A4 只允许 app 层有事务注解），
 * 它假设调用方已经开启事务 —— 这不是"隐含契约"，而是唯一能让"闭合 + 插入 + outbox"原子化的位置。
 * 若在仓储层自己开事务，outbox 就会落在另一个事务里，事件与数据可能不一致。
 */
public abstract class AbstractTemporalRepository<T extends TemporalEntity> implements TemporalRepository<T> {

    protected final String table;
    protected final TemporalWriteGuard guard;
    protected final ClockProvider clock;

    protected AbstractTemporalRepository(String table, TemporalWriteGuard guard, ClockProvider clock) {
        this.table = Objects.requireNonNull(table, "table 不能为空");
        this.guard = Objects.requireNonNull(guard, "guard 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /* ======================= 子类必须实现的三个持久化动作 ======================= */

    /** 读一行：谓词由 {@link TemporalQuery} 决定，实现方必须使用 TenantContext 的租户。 */
    protected abstract Optional<T> loadOne(String entityId, TemporalQuery query);

    /**
     * CAS 闭合当前热行。
     *
     * @return 受影响行数（必须为 1，否则说明被并发闭合）
     */
    protected abstract int casCloseCurrent(T current, Instant closingValidTo, Instant transactionNow, String actorId);

    /** 插入一个新版本行。 */
    protected abstract void insertRow(T row);

    /* ======================= 可覆写的域内钩子 ======================= */

    /**
     * 操作人。
     *
     * <p>从 {@link ActorContext} 取；未设置时返回 {@link ActorContext#ANONYMOUS}（不是 null），
     * 因为 {@code created_by / updated_by} 在库里是 NOT NULL ——
     * 返回 null 会让第一次写入直接撞约束（2026-11-06 实测暴露）。
     * 领域若需要更精确的身份，可覆写本方法。</p>
     */
    protected String currentActorId() {
        return ActorContext.current();
    }

    protected ErrorCode notFoundError() {
        return KernelErrorCode.RESOURCE_NOT_FOUND;
    }

    protected ErrorCode conflictError() {
        return KernelErrorCode.TEMPORAL_CONFLICT;
    }

    /* ======================= 模板实现 ======================= */

    @Override
    public Optional<T> findCurrent(String entityId) {
        requireId(entityId);
        return loadOne(entityId, TemporalQuery.current(clock.now()));
    }

    @Override
    public Optional<T> findAsOf(String entityId, Instant asOf, Instant asKnownAt) {
        requireId(entityId);
        // as_of / as_known_at 的组合校验在 TemporalQuery 构造器内完成（非法组合 → 400）
        TemporalQuery query = TemporalQuery.of(asOf, asKnownAt, clock.now());
        return loadOne(entityId, query);
    }

    @Override
    public T insert(T entity, Instant effectiveFrom) {
        Objects.requireNonNull(entity, "entity 不能为空");
        Objects.requireNonNull(effectiveFrom, "effectiveFrom 不能为空");
        requireId(entity.getId());

        Instant now = clock.now();
        entity.setTenantId(resolveTenant(entity.getTenantId()));
        entity.setVersionNo(1);
        entity.stampAsNewVersion(effectiveFrom, now, RecordStatus.resolve(effectiveFrom, now));
        if (entity.getCreatedBy() == null) {
            entity.setCreatedBy(currentActorId());
        }
        entity.setUpdatedBy(currentActorId());

        guard.assertInsertAllowed(table, entity);
        insertRow(entity);
        return entity;
    }

    @Override
    public T closeAndInsert(T entity, Instant effectiveFrom) {
        Objects.requireNonNull(entity, "entity 不能为空");
        Objects.requireNonNull(effectiveFrom, "effectiveFrom 不能为空");
        requireId(entity.getId());

        Instant now = clock.now();
        T current = requireCurrent(entity.getId());

        // 1) 先对齐"跨版本不变"的列，再做不可变列校验：
        //    否则调用方漏传 tenantId 都会被误判为"改了 tenant_id"
        entity.setId(current.getId());
        entity.setTenantId(current.getTenantId());
        entity.setVersionNo(current.getVersionNo() + 1);

        guard.assertNewVersionAllowed(table, WriteActorContext.current(),
                current.columnSnapshot(), entity.columnSnapshot());

        // 2) 时态字段由系统重塑（忽略调用方传入值），这是"时态字段不出现在 API 入参"的落地处
        RecordStatus status = RecordStatus.resolve(effectiveFrom, now);
        entity.stampAsNewVersion(effectiveFrom, now, status);
        if (entity.getCreatedBy() == null) {
            entity.setCreatedBy(current.getCreatedBy());
        }
        entity.setUpdatedBy(currentActorId());

        // 3) 闭合旧行（CAS），再插入新行；顺序不能反：
        //    先闭合可以让"同一实体的热行唯一"在事务内的最长时间里保持为真，
        //    也保证排他约束在插入瞬间不会看到两条热行
        closeCurrent(current, effectiveFrom, now);

        // 4) 插入新版本
        insertRow(entity);
        return entity;
    }

    @Override
    public void close(T entity, Instant effectiveFrom) {
        Objects.requireNonNull(entity, "entity 不能为空");
        Objects.requireNonNull(effectiveFrom, "effectiveFrom 不能为空");
        requireId(entity.getId());

        Instant now = clock.now();
        T current = requireCurrent(entity.getId());

        // 终止也是"系统闭合"，只能碰闭合列；显式过一遍白名单，防止有人给闭合 SQL 加业务列
        guard.assertClosureColumns(table, TemporalSqlBuilder.CLOSURE_COLUMNS);

        closeCurrent(current, effectiveFrom, now);
    }

    /* ======================= 内部工具 ======================= */

    private void closeCurrent(T current, Instant effectiveFrom, Instant now) {
        // 只有 effectiveFrom 严格晚于旧行的 valid_from，才切分 valid 轴；
        // 否则（计划态翻转 / 事后更正）只闭合 tx 轴，避免产生空区间
        Instant closingValidTo = effectiveFrom.isAfter(current.getValidFrom())
                ? effectiveFrom
                : current.getValidTo();

        int affected = casCloseCurrent(current, closingValidTo, now, currentActorId());
        if (affected != 1) {
            throw new BizException(conflictError(),
                    table + " id=" + current.getId() + " version=" + current.getVersionNo()
                            + " 期望闭合 1 行，实际 " + affected + " 行");
        }
    }

    private T requireCurrent(String entityId) {
        return findCurrent(entityId).orElseThrow(() -> new BizException(notFoundError(),
                table + " id=" + entityId + " 不存在当前有效行"));
    }

    private String resolveTenant(String entityTenantId) {
        String contextTenant = TenantContext.require();
        if (entityTenantId != null && !entityTenantId.equals(contextTenant)) {
            throw new BizException(KernelErrorCode.TENANT_MISSING,
                    "实体租户与上下文租户不一致：" + entityTenantId + " vs " + contextTenant);
        }
        return contextTenant;
    }

    private static void requireId(String entityId) {
        if (entityId == null || entityId.isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "实体 ID 不能为空");
        }
    }
}
