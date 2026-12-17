package com.orgauth.authz.api;

import com.orgauth.authz.app.OrgAssignmentAppService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.time.TimeParams;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 组织维度的任职查询（authz 域）：
 * <ul>
 *   <li>{@code GET /api/v1/org-assignments?org_unit_id=<id>&as_of=<date>} —— 单节点明细；</li>
 *   <li>{@code GET /api/v1/org-assignments/count?org_unit_ids=a,b,c&as_of=<date>} —— 批量在职人数。</li>
 * </ul>
 *
 * <p><b>为什么用 {@code /org-assignments} 而不是 {@code /assignments}</b>：{@code /api/v1/assignments}
 * 是 assign 服务的写接口（POST 建任职 / PUT / POST {id}/end）。若本接口也占用该前缀，Vite 代理
 * 或网关按前缀分发时会把 assign 的写请求整体劫持到 authz —— 表现为 404/方法不允许，且难以定位。
 * 本接口是"按组织看任职"的只读投影，独立前缀才不产生歧义。</p>
 *
 * <p><b>为什么由 authz 提供</b>：任职快照属于 authz 域，org 服务直接读 {@code orgauth_authz} schema
 * 会破坏 TD-007 的跨域边界。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/org-assignments", produces = "application/json;charset=UTF-8")
public class OrgAssignmentController {

    /** 一次批量计数最多接受的组织数：防止超长 URL 与超大 IN 列表打穿数据库。 */
    private static final int MAX_ORG_UNITS = 200;

    private final OrgAssignmentAppService appService;

    public OrgAssignmentController(OrgAssignmentAppService appService) {
        this.appService = appService;
    }

    /**
     * @param orgUnitId 组织节点 ID（必填）
     * @param asOf      业务时点：支持 {@code 2026-01-01} 或带时区 ISO-8601；缺省为当前
     */
    @GetMapping
    public ApiResponse<OrgAssignmentAppService.OrgAssignmentsView> list(
            @RequestParam(name = "org_unit_id") String orgUnitId,
            @RequestParam(name = "as_of", required = false) String asOf) {
        return ApiResponse.ok(appService.listByOrgUnit(orgUnitId, TimeParams.parseOptional(asOf)));
    }

    /**
     * 批量在职人数：{@code {"counts":{"<orgId>":n}}}。
     *
     * <p>无任职的组织返回 0（不是缺 key、不是 null）；参数为空或只有逗号 → 400。</p>
     *
     * @param orgUnitIds 逗号分隔的组织 ID（必填）
     * @param asOf       业务时点；缺省为当前
     */
    @GetMapping("/count")
    public ApiResponse<OrgAssignmentAppService.OrgAssignmentCountsView> count(
            @RequestParam(name = "org_unit_ids", required = false) String orgUnitIds,
            @RequestParam(name = "as_of", required = false) String asOf) {
        List<String> ids = parseOrgUnitIds(orgUnitIds);
        if (ids.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "org_unit_ids 不能为空（形如 org_unit_ids=a,b,c）");
        }
        if (ids.size() > MAX_ORG_UNITS) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "org_unit_ids 单次最多 " + MAX_ORG_UNITS + " 个");
        }
        return ApiResponse.ok(appService.countByOrgUnits(ids, TimeParams.parseOptional(asOf)));
    }

    /** 逗号/空白分隔 → 去空、去重、保序；不合法时返回空列表（由调用方转 400）。 */
    static List<String> parseOrgUnitIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String id = part.trim();
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return new ArrayList<>(ids);
    }
}
