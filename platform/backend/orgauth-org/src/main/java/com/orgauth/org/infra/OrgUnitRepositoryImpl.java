package com.orgauth.org.infra;

import com.orgauth.common.error.ErrorCode;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.temporal.AbstractTemporalRepository;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.domain.OrgUnit;
import com.orgauth.org.domain.OrgUnitRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * org_unit 的仓储实现：只回答"怎么读一行 / 怎么闭一行 / 怎么插一行"。
 *
 * <p><b>为什么这里的方法体这么短是好事：</b>
 * 时态写入的顺序（校验 → 闭合 → 插入）已经在 {@link AbstractTemporalRepository} 里固化了，
 * 本类如果出现 if/else，说明边界漏了 —— 要么业务规则漏在 domain，要么持久化细节漏在 SQL。
 * 其他域照抄时，只需要替换表名、Mapper、以及两个错误码。
 *
 * <p><b>为什么错误码要覆写：</b>
 * 内核默认抛 TS-COM-2001，而 org 的对外契约是 TS-ORG-2002。
 * 让域自己决定错误码，既保留内核的通用性，又满足错误码分段规范（§8.3）。
 */
@Repository
public class OrgUnitRepositoryImpl extends AbstractTemporalRepository<OrgUnit> implements OrgUnitRepository {

    private final OrgUnitMapper mapper;
    private final ChangePreviewMapper previewMapper;

    public OrgUnitRepositoryImpl(OrgUnitMapper mapper, ChangePreviewMapper previewMapper,
                                 TemporalWriteGuard guard, ClockProvider clock) {
        super("org_unit", guard, clock);
        this.mapper = mapper;
        this.previewMapper = previewMapper;
    }

    @Override
    protected Optional<OrgUnit> loadOne(String entityId, TemporalQuery query) {
        // 租户永远从上下文取，绝不从入参取：这是"忘记传租户"无法发生的物理保证
        return Optional.ofNullable(mapper.selectOne(TenantContext.require(), entityId, query));
    }

    @Override
    protected int casCloseCurrent(OrgUnit current, Instant closingValidTo, Instant transactionNow, String actorId) {
        return mapper.casCloseCurrent(
                current.getTenantId(),
                current.getId(),
                current.getVersionNo(),
                closingValidTo,
                transactionNow,
                actorId);
    }

    @Override
    protected void insertRow(OrgUnit row) {
        int affected = mapper.insertVersion(row);
        if (affected != 1) {
            // 插入失败通常是约束冲突（U01 编码唯一 / GiST 排他）；让数据库做最后裁判
            throw new IllegalStateException("org_unit 插入未生效，affected=" + affected);
        }
    }

    @Override
    protected ErrorCode notFoundError() {
        // 契约 §0.3 没有"组织不存在"的业务码，用内核 404；对外仍是 404 + trace_id
        return KernelErrorCode.RESOURCE_NOT_FOUND;
    }

    @Override
    protected ErrorCode conflictError() {
        // 时态并发冲突：契约 §0.3 没有单列该码，内核用 409；前端按 HTTP 状态码处理（表单内联提示）
        return KernelErrorCode.TEMPORAL_CONFLICT;
    }

    @Override
    public boolean existsByCode(String orgCode) {
        return mapper.countByCode(TenantContext.require(), orgCode) > 0;
    }

    @Override
    public Optional<OrgUnit> findCurrentByCode(String orgCode) {
        return Optional.ofNullable(mapper.selectCurrentByCode(
                TenantContext.require(), orgCode, TemporalQuery.current(clock.now())));
    }

    @Override
    public String findLatestOrgNameByCode(String orgCode) {
        return mapper.selectLatestNameByCode(TenantContext.require(), orgCode);
    }

    @Override
    public List<OrgUnit> findChildren(String parentId) {
        return mapper.selectByParent(TenantContext.require(), parentId,
                TemporalQuery.current(clock.now()));
    }

    @Override
    public int countActiveAssignments(String orgUnitId) {
        // 复用预览的只读查询，保证"撤销拦截"与"变更预览 R03"数的是同一批人，
        // 否则会出现"预览说 0 人、撤销说有 2 人"的自相矛盾。
        return previewMapper.countActiveAssignments(TenantContext.require(), orgUnitId);
    }
}
