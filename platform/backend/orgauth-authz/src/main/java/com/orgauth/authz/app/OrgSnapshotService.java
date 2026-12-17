package com.orgauth.authz.app;

import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 给 SDK 的组织边快照：child_id + parent_id。 */
@Service
public class OrgSnapshotService {

    private final AuthzQueryMapper mapper;
    private final ClockProvider clock;

    public OrgSnapshotService(AuthzQueryMapper mapper, ClockProvider clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Result snapshot(String viewCode) {
        String tenant = TenantContext.require();
        String view = (viewCode == null || viewCode.isBlank()) ? "ADMIN" : viewCode.trim();
        String viewId = mapper.selectViewId(tenant, view);
        if (viewId == null) return new Result(view, List.of(), 0);
        Instant now = clock.now();
        // S7 决议：查询侧已参数化收 asOf，但本接口对外仍是"恒当前态"，固定传 now()，不暴露时点
        List<Map<String, Object>> edges = mapper.selectOrgEdges(tenant, viewId, now, now);
        return new Result(view, edges, edges.size());
    }

    public record Result(String viewCode, List<Map<String, Object>> edges, int count) {
    }
}
