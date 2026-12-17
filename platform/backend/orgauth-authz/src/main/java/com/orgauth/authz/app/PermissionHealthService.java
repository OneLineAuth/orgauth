package com.orgauth.authz.app;

import com.orgauth.authz.infra.PermissionHealthMapper;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 权限体检报告：管理端只读汇总。 */
@Service
public class PermissionHealthService {

    private final PermissionHealthMapper mapper;

    public PermissionHealthService(PermissionHealthMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> report(int days) {
        String tenant = TenantContext.require();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("counts", mapper.counts(tenant));
        out.put("orphaned_policies", mapper.orphanedPolicies(tenant));
        out.put("all_scope_roles", mapper.allScopeRoles(tenant));
        out.put("unused_roles", mapper.unusedRoles(tenant));
        List<Map<String, Object>> stats = mapper.decisionStats(tenant, days);
        long allow = 0;
        long deny = 0;
        for (Map<String, Object> row : stats) {
            long n = ((Number) row.getOrDefault("count", 0)).longValue();
            if ("ALLOW".equals(String.valueOf(row.get("decision")))) allow += n;
            if ("DENY".equals(String.valueOf(row.get("decision")))) deny += n;
        }
        Map<String, Object> decisions = new LinkedHashMap<>();
        decisions.put("allow", allow);
        decisions.put("deny", deny);
        decisions.put("total", allow + deny);
        decisions.put("deny_rate", allow + deny == 0 ? 0 : Math.round(deny * 1000.0 / (allow + deny)) / 10.0);
        decisions.put("top_denied_parties", mapper.topDeniedParties(tenant, days));
        decisions.put("top_denied_actions", mapper.topDeniedActions(tenant, days));
        out.put("decision_window_days", days);
        out.put("decisions", decisions);
        return out;
    }
}
