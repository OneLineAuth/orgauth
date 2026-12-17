package com.orgauth.authz.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.authz.infra.AuthzGrantRow;
import com.orgauth.authz.infra.AuthzQueryMapper;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** visible-orgs：把某人在某动作上的范围策略翻译成当前视图的组织 ID 列表。 */
@Service
public class VisibleOrgsService {

    /** 早期版本：{@code as_of} 晚于当前时间时的拒绝理由（{@code data.reason}）。 */
    static final String AS_OF_IN_FUTURE = "AS_OF_IN_FUTURE";

    private final AuthzQueryMapper mapper;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;

    public VisibleOrgsService(AuthzQueryMapper mapper, ClockProvider clock, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    /**
     * 存量入口（不传时点）：<b>行为与改造前逐字一致</b>——两轴同取 now。
     *
     * <p>保留它是为了 36 个页面与已接入的业务系统：任何一处都不该因为"多了一个可选参数"
     * 而重新计算一遍范围。</p>
     */
    @Transactional(readOnly = true)
    public Result visible(String partyId, String action, String viewCode) {
        return visible(partyId, action, viewCode, null);
    }

    /**
     * 带业务时点的入口（AI 能力）。
     *
     * <p><b>两轴必须分开</b>（与 {@code AuthzQueryMapper} 的既有语义一致）：
     * <ul>
     *   <li><b>valid 轴</b> = {@code as_of}：那一刻组织/任职的业务事实。
     *       {@code ORG_TREE} 的子树展开因此用的是"当时的层级"（{@code h.path <@ :path} 叠加
     *       {@code valid_from <= as_of < valid_to}），不会拿今天的树去展开历史范围；</li>
     *   <li><b>transaction 轴</b> = {@code now}：我们"现在知道"的版本，即
     *       {@code transaction_to = 'infinity'} 的当前认知行。这样同一个 {@code as_of}
     *       反复回放得到同一答案，不会随认知时点漂移。</li>
     * </ul>
     *
     * <p><b>为什么一条 SQL 都不用改：</b>{@code AuthzQueryMapper.xml} 里的四条查询
     * 早已把两轴都参数化（{@code valid_from <= asOf} / {@code transaction_from <= asKnownAt}），
     * 历史上就为"历史回放"留好了口子。这里只是把 valid 轴从 now 换成请求值。</p>
     *
     * <p><b>守卫：</b>{@code as_of} 不得晚于 now（不允许用未来时点取范围——那等于提前看到
     * 尚未生效的组织结构）。违反 → 400 {@code TS-COM-9001} +
     * {@code data.reason=AS_OF_IN_FUTURE}，<b>不新增对外契约码</b>。</p>
     */
    @Transactional(readOnly = true)
    public Result visible(String partyId, String action, String viewCode, Instant requestAsOf) {
        String tenant = TenantContext.require();
        String view = (viewCode == null || viewCode.isBlank()) ? "ADMIN" : viewCode.trim();
        String viewId = mapper.selectViewId(tenant, view);
        if (viewId == null) {
            return new Result(view, List.of(), 0, "VIEW_NOT_FOUND");
        }
        Instant now = clock.now();
        // 只在这一个地方把"请求时点"解析成"valid 轴用哪个时刻"，后续所有查询共用。
        Instant asOf = validAt(requestAsOf, now);
        List<AuthzGrantRow> grants = mapper.selectGrantsIncludingPositions(tenant, partyId, action, asOf, now);
        if (grants == null || grants.isEmpty()) {
            // 兼容只实现 v1 selectGrants 的调用方/测试；生产两者同源。
            grants = mapper.selectGrants(tenant, partyId, action, asOf, now);
        }
        if (grants.isEmpty()) {
            return new Result(view, List.of(), 0, "NO_GRANT");
        }

        Set<String> ids = new LinkedHashSet<>();
        boolean all = false;
        boolean selfOnly = false;
        for (AuthzGrantRow grant : grants) {
            String rule = grant.getScopeRuleType();
            if (rule == null) {
                if ("GLOBAL".equals(grant.getScopeType())) all = true;
                continue;
            }
            switch (rule) {
                case "ALL" -> all = true;
                case "ORG_TREE" -> {
                    String orgId = extractOrgId(grant.getScopeRuleValue());
                    if (orgId == null) continue;
                    // valid 轴 = as_of（当时的路径与子树形状），transaction 轴 = now（当前认知）。
                    String path = mapper.selectOrgPath(tenant, grant.getViewId(), orgId, asOf, now);
                    if (path == null) continue;
                    ids.addAll(mapper.selectSubtreeOrgIds(tenant, grant.getViewId(), path, asOf, now));
                }
                case "SELF" -> selfOnly = true;
                case "COLLECTION" -> {
                    String collectionId = extractCollectionId(grant.getScopeRuleValue());
                    if (collectionId != null) {
                        ids.addAll(mapper.selectCollectionOrgIds(tenant, collectionId));
                    }
                }
                default -> { /* unsupported: fail-closed by omission */ }
            }
        }
        if (all) ids.addAll(mapper.selectAllOrgIds(tenant, viewId, asOf, now));

        String reason = all ? "ALL" : selfOnly ? "SELF" : ids.isEmpty() ? "NO_VISIBLE_ORG" : "SCOPED";
        return new Result(view, List.copyOf(ids), ids.size(), reason);
    }

    /**
     * 解析 valid 轴时刻。
     *
     * <p>不传 = now（存量语义）；传了未来时刻 = 400。注意这里<b>不做</b>"as_of 早于今天就走
     * 另一条逻辑"的分支：同一条 SQL 同时服务实时与回放，多一个分支只会多一处漂移。</p>
     */
    private static Instant validAt(Instant requestAsOf, Instant now) {
        if (requestAsOf == null) {
            return now;
        }
        if (requestAsOf.isAfter(now)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("reason", AS_OF_IN_FUTURE);
            data.put("as_of", requestAsOf.toString());
            data.put("now", now.toString());
            throw BizException.withData(KernelErrorCode.INVALID_ARGUMENT,
                    "as_of 不能晚于当前时间（不允许用未来时点取可见范围）：as_of=" + requestAsOf
                            + "，当前时间=" + now,
                    data);
        }
        return requestAsOf;
    }

    private String extractCollectionId(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode node = objectMapper.readTree(json).get("collection_id");
            return node == null || node.isNull() ? null : node.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private String extractOrgId(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode node = objectMapper.readTree(json).get("org_unit_id");
            return node == null || node.isNull() ? null : node.asText();
        } catch (Exception e) {
            return null;
        }
    }

    public record Result(String viewCode, List<String> orgUnitIds, int count, String reason) {
    }
}
