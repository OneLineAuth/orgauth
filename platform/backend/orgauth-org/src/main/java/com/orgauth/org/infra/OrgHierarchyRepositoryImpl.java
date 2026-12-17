package com.orgauth.org.infra;

import com.orgauth.common.temporal.AbstractTemporalRepository;
import com.orgauth.common.temporal.TemporalQuery;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.domain.OrgHierarchy;
import com.orgauth.org.domain.OrgHierarchyRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * org_hierarchy 的仓储实现。
 *
 * <p>时态写入顺序由 {@link AbstractTemporalRepository} 固化，这里只补两个"层级特有的读"：
 * 按 child 取当前层级行、整棵树。两者都强制走租户上下文。</p>
 */
@Repository
public class OrgHierarchyRepositoryImpl extends AbstractTemporalRepository<OrgHierarchy>
        implements OrgHierarchyRepository {

    private final OrgHierarchyMapper mapper;

    public OrgHierarchyRepositoryImpl(OrgHierarchyMapper mapper, TemporalWriteGuard guard, ClockProvider clock) {
        super("org_hierarchy", guard, clock);
        this.mapper = mapper;
    }

    @Override
    protected Optional<OrgHierarchy> loadOne(String entityId, TemporalQuery query) {
        return Optional.ofNullable(mapper.selectOne(TenantContext.require(), entityId, query));
    }

    @Override
    protected int casCloseCurrent(OrgHierarchy current, Instant closingValidTo, Instant transactionNow,
                                  String actorId) {
        return mapper.casCloseCurrent(current.getTenantId(), current.getId(), current.getVersionNo(),
                closingValidTo, transactionNow, actorId);
    }

    @Override
    protected void insertRow(OrgHierarchy row) {
        int affected = mapper.insertVersion(row);
        if (affected != 1) {
            throw new IllegalStateException("org_hierarchy 插入未生效，affected=" + affected);
        }
    }

    /** 某节点在当前视图下的层级行（用于定位它的 path / depth）。 */
    public OrgHierarchy findCurrentByChild(String viewId, String childId) {
        return mapper.selectCurrentByChild(TenantContext.require(), viewId, childId);
    }

    public String findViewIdByCode(String viewCode) {
        return mapper.selectViewIdByCode(TenantContext.require(), viewCode);
    }

    public List<OrgTreeNodeRow> findTree(String viewId, String parentId) {
        return findTree(viewId, parentId, TemporalQuery.current(clock.now()));
    }

    /**
     * 按指定时间轴取树。
     *
     * <p>2026-11-06 修复：之前这里只有 {@code TemporalQuery.current(...)} 一种叫法，
     * 导致前端时光机拖到历史时点，树返回的仍是今天的数据（"历史快照"徽章在骗人）。
     * Mapper 一直支持三场景谓词，只是没有把参数传进来。</p>
     */
    public List<OrgTreeNodeRow> findTree(String viewId, String parentId, TemporalQuery query) {
        return mapper.selectTree(TenantContext.require(), viewId, parentId, null, query);
    }

    /**
     * 按关键字取“命中节点 + 完整祖先链”。
     *
     * <p>SQL 内用 ltree 祖先判断，只回传命中路径；不把整棵树拉回应用层过滤。</p>
     */
    public List<OrgTreeNodeRow> findTree(String viewId, String parentId, String keyword,
                                         TemporalQuery query) {
        return mapper.selectTree(TenantContext.require(), viewId, parentId, keyword, query);
    }
}
