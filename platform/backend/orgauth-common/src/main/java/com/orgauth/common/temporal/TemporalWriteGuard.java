package com.orgauth.common.temporal;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 时态写入守卫：写入前的最后一道应用层闸门。
 *
 * <p><b>为什么需要它（而不是只靠 Code Review）：</b>
 * 冻结包 §3 的"永不可变列"一旦被 UPDATE，历史数据就永久失真且无法回滚（旧值被覆盖，没有副本）。
 * 数据库层面虽然可以加触发器，但触发器报出的错误无法带业务语义，前端只能看到 "constraint violation"。
 * 应用层守卫的价值是：在事务内、在任何 UPDATE 之前，用明确的错误码拒绝，并指出是哪一列。
 *
 * <p><b>三道检查：</b>
 * <ol>
 *   <li>{@link #assertNewVersionAllowed}：新版本行的不可变列必须与旧版本**逐列相等**。</li>
 *   <li>{@link #assertInsertAllowed}：新建行必须是 version_no=1，且不能直接插 SUPERSEDED。</li>
 *   <li>{@link #assertClosureColumns}：唯一合法的 UPDATE 只能碰闭合列，
 *       出现任何业务列即视为"原地 UPDATE"，直接拒绝（规范 §10）。</li>
 * </ol>
 *
 * <p>注意这里比较的是"实体快照"而不是 SQL 文本：快照由实体自己声明（{@link TemporalEntity#columnSnapshot()}），
 * 所以换 ORM 不影响守卫逻辑，这是内核与持久化技术解耦的一部分。
 */
public class TemporalWriteGuard {

    private final TemporalColumnPolicy policy;

    public TemporalWriteGuard(TemporalColumnPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy 不能为空");
    }

    public TemporalColumnPolicy policy() {
        return policy;
    }

    /**
     * 新版本写入前的校验。
     *
     * @param table   物理表名
     * @param actor   写入者身份
     * @param before  当前热行的快照
     * @param after   待插入新版本行的快照
     */
    public void assertNewVersionAllowed(String table, WriteActor actor,
                                        Map<String, Object> before, Map<String, Object> after) {
        Objects.requireNonNull(before, "before 快照不能为空");
        Objects.requireNonNull(after, "after 快照不能为空");
        Objects.requireNonNull(actor, "actor 不能为空");

        Set<String> immutable = policy.immutableColumns(table);
        Set<String> systemOnly = policy.systemOnlyColumns(table);

        Set<String> violatedImmutable = new LinkedHashSet<>();
        Set<String> violatedSystemOnly = new LinkedHashSet<>();

        for (String column : immutable) {
            if (changed(before, after, column)) {
                violatedImmutable.add(column);
            }
        }
        if (!actor.isSystem()) {
            for (String column : systemOnly) {
                if (changed(before, after, column)) {
                    violatedSystemOnly.add(column);
                }
            }
        }

        if (!violatedImmutable.isEmpty()) {
            throw new BizException(KernelErrorCode.IMMUTABLE_COLUMN,
                    table + " 不可变列被修改：" + violatedImmutable);
        }
        if (!violatedSystemOnly.isEmpty()) {
            throw new BizException(KernelErrorCode.SYSTEM_ONLY_COLUMN,
                    table + " 仅系统可写列被业务方修改：" + violatedSystemOnly);
        }
    }

    /** 新建行校验：版本号必须从 1 开始，状态不能是终态。 */
    public void assertInsertAllowed(String table, TemporalEntity entity) {
        Objects.requireNonNull(entity, "entity 不能为空");
        if (entity.getVersionNo() != 1) {
            throw new BizException(KernelErrorCode.IMMUTABLE_COLUMN,
                    table + " 新建行 version_no 必须为 1，实际=" + entity.getVersionNo());
        }
        if (entity.getRecordStatus() == RecordStatus.SUPERSEDED) {
            throw new BizException(KernelErrorCode.IMMUTABLE_COLUMN,
                    table + " 新建行不允许直接写入 SUPERSEDED 状态");
        }
    }

    /**
     * 闭合 UPDATE 的列白名单校验。
     *
     * <p>基础设施层在发出 UPDATE 前调用（用固定常量集合），单测也会用它来断言
     * "不存在任何只改业务列的 UPDATE 语句"。
     */
    public void assertClosureColumns(String table, Set<String> updatedColumns) {
        if (updatedColumns == null || updatedColumns.isEmpty()) {
            throw new BizException(KernelErrorCode.IN_PLACE_UPDATE_FORBIDDEN,
                    table + " 闭合语句未声明更新列");
        }
        Set<String> illegal = new LinkedHashSet<>(updatedColumns);
        illegal.removeAll(TemporalSqlBuilder.CLOSURE_COLUMNS);
        if (!illegal.isEmpty()) {
            throw new BizException(KernelErrorCode.IN_PLACE_UPDATE_FORBIDDEN,
                    table + " 出现业务列原地 UPDATE：" + illegal);
        }
    }

    private static boolean changed(Map<String, Object> before, Map<String, Object> after, String column) {
        // 列不在快照中 = 该实体未声明此列，跳过（fail-open）。因此配套测试会断言
        // "配置中的每一列都必须出现在实体快照里"，把 fail-open 的风险锁在 CI。
        if (!before.containsKey(column) || !after.containsKey(column)) {
            return false;
        }
        return !Objects.equals(before.get(column), after.get(column));
    }
}
