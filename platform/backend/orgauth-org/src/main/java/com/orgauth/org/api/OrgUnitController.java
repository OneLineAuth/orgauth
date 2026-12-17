package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.time.TimeParams;
import com.orgauth.contract.org.CreateOrgUnitRequest;
import com.orgauth.contract.org.OrgUnitResponse;
import com.orgauth.contract.org.UpdateOrgUnitRequest;
import com.orgauth.org.app.OrgUnitAppService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 组织单元 API —— 对齐《P0 接口契约 v1.0》§3（POST / PUT / GET）+ 双时态查询。
 *
 * <p>本类只做三件事：解析参数、调 app、包响应。没有任何 if 业务判断 ——
 * 一旦这里出现"如果编码重复则…"，事务边界与错误码就会散落两层。
 *
 * <p><b>为什么是 PUT 而不是 PATCH</b>：契约 §3 冻结的是 PUT。语义上仍是部分字段更新
 * （DTO 只含 org_name / legal_entity_id / ext），方法与契约一致，避免前端按文档写完却 405。
 *
 * <p><b>为什么没有物理删除</b>：冻结包 §3 与 CI G6 都禁止 DELETE；DELETE 一律映射为
 * "闭合 valid_to"。客户端看到的语义与数据库发生的事有意不同，已在 README 说明。
 *
 * <p><b>契约里其余 P0 接口不在本类</b>（骨架未实现，不给会 500 的路径）：
 * <ul>
 *   <li>GET /api/v1/org-tree → 需 org_hierarchy + position 聚合</li>
 *   <li>POST /api/v1/org-changes/preview、/org-changes、/{id}/execute → 变更域</li>
 *   <li>POST /api/v1/auth/me、/api/v1/check、GET /roles/{id}/permissions → authz 服务</li>
 * </ul>
 * 对应契约类型（OrgTreeNode / ChangePreviewResponse / MeResponse / CheckResponse）已按契约建好，
 * 实现端点时直接复用，不需要再改 DTO。
 */
@RestController
@RequestMapping(value = "/api/v1/org-units", produces = "application/json;charset=UTF-8")
public class OrgUnitController {

    private final OrgUnitAppService appService;

    public OrgUnitController(OrgUnitAppService appService) {
        this.appService = appService;
    }

    @PostMapping(consumes = "application/json")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OrgUnitResponse> create(@Valid @RequestBody CreateOrgUnitRequest request) {
        return ApiResponse.ok(appService.create(request));
    }

    /**
     * 三场景统一入口（冻结包 §8.2）：
     * <ul>
     *   <li>无参数 → 当前态</li>
     *   <li>as_of → 业务时点</li>
     *   <li>as_of + as_known_at → 审计举证</li>
     *   <li>只传 as_known_at → 400（TS-COM-1001）</li>
     * </ul>
     */
    @GetMapping("/{orgUnitId}")
    public ApiResponse<OrgUnitResponse> get(@PathVariable String orgUnitId,
                                            @RequestParam(name = "as_of", required = false) String asOf,
                                            @RequestParam(name = "as_known_at", required = false) String asKnownAt) {
        return ApiResponse.ok(appService.get(orgUnitId, TimeParams.parseOptional(asOf),
                TimeParams.parseOptional(asKnownAt)));
    }

    /**
     * 改部门（契约 §3 只允许 org_name / legal_entity_id / ext）。
     *
     * <p>返回的是**新版本行**（version_no + 1），不是把原行改了一遍。
     * 客户端必须用返回的 version_no 更新本地缓存与乐观锁提示。
     */
    @PutMapping(value = "/{orgUnitId}", consumes = "application/json")
    public ApiResponse<OrgUnitResponse> update(@PathVariable String orgUnitId,
                                               @Valid @RequestBody UpdateOrgUnitRequest request) {
        return ApiResponse.ok(appService.update(orgUnitId, request));
    }

    /** 撤销：语义是 valid_to 闭合 + record_status = SUPERSEDED，不是物理删除。 */
    @DeleteMapping("/{orgUnitId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void dissolve(@PathVariable String orgUnitId,
                         @RequestParam(name = "effective_from", required = false) String effectiveFrom) {
        appService.dissolve(orgUnitId, TimeParams.parseOptional(effectiveFrom));
    }
}
