package com.orgauth.assign.infra;

import com.orgauth.assign.domain.Assignment;
import com.orgauth.assign.domain.AssignmentRepository;
import com.orgauth.common.temporal.AbstractTemporalRepository;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

/**
 * assignment 的仓储实现：只回答"怎么读一行 / 怎么闭一行 / 怎么插一行"。
 *
 * <p>时态写入的顺序已经在 {@link AbstractTemporalRepository} 固化，
 * 本类出现 if/else 就说明职责漏了。与 {@code OrgUnitRepositoryImpl} 逐行同构，
 * 替换点只有：表名、Mapper、需要的错误码。</p>
 */
@Repository
public class AssignmentRepositoryImpl extends AbstractTemporalRepository<Assignment>
        implements AssignmentRepository {

    private final AssignmentMapper mapper;

    public AssignmentRepositoryImpl(AssignmentMapper mapper, TemporalWriteGuard guard, ClockProvider clock) {
        super("assignment", guard, clock);
        this.mapper = mapper;
    }

    @Override
    protected Optional<Assignment> loadOne(String entityId, TemporalQuery query) {
        // 租户永远从上下文取，绝不从入参取：这是"忘记传租户"无法发生的物理保证
        return Optional.ofNullable(mapper.selectOne(TenantContext.require(), entityId, query));
    }

    @Override
    protected int casCloseCurrent(Assignment current, Instant closingValidTo, Instant transactionNow, String actorId) {
        return mapper.casCloseCurrent(
                current.getTenantId(),
                current.getId(),
                current.getVersionNo(),
                closingValidTo,
                transactionNow,
                actorId);
    }

    @Override
    protected void insertRow(Assignment row) {
        int affected = mapper.insertVersion(row);
        if (affected != 1) {
            throw new IllegalStateException("assignment 插入未生效，affected=" + affected);
        }
    }

    /** 供应用层做"已存在主任职"的可读提示；最终裁判仍是数据库的 X01 排他约束。 */
    public int countActivePrimary(String partyId) {
        return countActivePrimary(partyId, clock.now());
    }

    /**
     * 指定时点的主职冲突检查。
     *
     * <p>调岗/未来生效任职必须按 {@code effectiveFrom} 检查：用 now 会把"到生效日才结束"
     * 的旧主职误判成冲突，也会放过"未来时点已有主职"的真冲突。</p>
     */
    public int countActivePrimary(String partyId, Instant at) {
        return mapper.countActivePrimary(TenantContext.require(), partyId, at);
    }

    @Override
    public Optional<Assignment> findVersion(String assignmentId, int versionNo) {
        return Optional.ofNullable(mapper.selectVersion(
                TenantContext.require(), assignmentId, versionNo));
    }
}
