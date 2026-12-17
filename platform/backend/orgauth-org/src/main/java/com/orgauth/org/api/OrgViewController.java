package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.org.app.OrgViewAdminService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 架构视图管理：列表 / 新建 / 修改（含启停）。
 *
 * <p>这是组织树下拉框的唯一数据源：前端不再写死 ADMIN / FUNCTIONAL / VIRTUAL
 * 与“行政架构 / 管理架构 / 虚拟架构”标签。视图编码只允许大写字母、数字、下划线，
 * 创建后不可改；显示名可改。</p>
 *
 * <p>停用一个仍有组织节点的视图会返回 409（{@code TS-ORG-1007}），
 * 避免下拉里少了视图、树却“静默变空”。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/org-views", produces = "application/json;charset=UTF-8")
public class OrgViewController {

    private final OrgViewAdminService appService;

    public OrgViewController(OrgViewAdminService appService) {
        this.appService = appService;
    }

    /** 视图列表；默认含已停用（active_only=true 时只返回启用视图）。 */
    @GetMapping
    public ApiResponse<List<OrgViewAdminService.OrgViewItem>> list(
            @RequestParam(name = "active_only", required = false, defaultValue = "false")
            boolean activeOnly) {
        return ApiResponse.ok(appService.list(activeOnly));
    }

    /** 新建视图：编码重复 409、编码不合法 400、名称为空 400。 */
    @PostMapping(consumes = "application/json")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OrgViewAdminService.OrgViewItem> create(
            @Valid @RequestBody CreateOrgViewRequest request) {
        return ApiResponse.ok(appService.create(request.viewCode(), request.viewName(),
                request.allowedOrgNatures(), request.membershipCarrier(),
                request.participatesInLegalReporting(), request.isActive()));
    }

    /** 修改视图（view_code 不可改）：停用带节点的视图 409。 */
    @PutMapping(value = "/{viewCode}", consumes = "application/json")
    public ApiResponse<OrgViewAdminService.OrgViewItem> update(
            @PathVariable String viewCode,
            @Valid @RequestBody UpdateOrgViewRequest request) {
        return ApiResponse.ok(appService.update(viewCode, request.viewName(),
                request.allowedOrgNatures(), request.membershipCarrier(),
                request.participatesInLegalReporting(), request.isActive()));
    }

    public record CreateOrgViewRequest(
            @NotBlank String viewCode,
            @NotBlank String viewName,
            List<String> allowedOrgNatures,
            String membershipCarrier,
            Boolean participatesInLegalReporting,
            Boolean isActive) {
    }

    /** 更新请求：字段可空 = 不修改；view_code 不在 body 里，避免“改编码”这种破坏契约的操作。 */
    public record UpdateOrgViewRequest(
            String viewName,
            List<String> allowedOrgNatures,
            String membershipCarrier,
            Boolean participatesInLegalReporting,
            Boolean isActive) {
    }
}
