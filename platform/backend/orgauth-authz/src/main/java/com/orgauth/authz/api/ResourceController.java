package com.orgauth.authz.api;

import com.orgauth.authz.app.ResourceAdminAppService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.contract.common.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 资源目录在线注册：资源类型 / 动作 / 权限，替代"写 SQL 预置"。
 *
 * <p>动作编码与资源编码的命名校验在 {@link ResourceAdminAppService}（唯一正则收口），
 * 控制层只做"非空"级别的形状校验，避免同一条规则写两份。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/resources", produces = "application/json;charset=UTF-8")
public class ResourceController {

    private final ResourceAdminAppService appService;

    public ResourceController(ResourceAdminAppService appService) {
        this.appService = appService;
    }

    /** 租户内资源类型列表（含动作数、权限数、启用状态），分页。 */
    @GetMapping
    public ApiResponse<PageResult<ResourceAdminAppService.ResourceListItem>> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(appService.list(page, size));
    }

    /**
     * 注册资源并同时生成 {@code resource:action} 权限行。
     *
     * <p>编码重复返回 409 {@code TS-RES-1001}；编码不合正则返回 400 {@code TS-COM-9001}。</p>
     */
    @PostMapping(consumes = "application/json")
    public ApiResponse<ResourceAdminAppService.ResourceRegisterResult> register(
            @Valid @RequestBody CreateResourceRequest request) {
        return ApiResponse.ok(appService.register(request.resourceCode(), request.resourceName(),
                request.actions().stream()
                        .map(action -> new ResourceAdminAppService.ActionSpec(action.code(), action.name()))
                        .toList()));
    }

    /**
     * 资源详情（只读）：动作清单（动作编码 / 名称 / 权限编码 / 是否启用）。
     *
     * <p>停用资源也可查看；本接口不提供任何编辑能力。</p>
     */
    @GetMapping("/{resourceCode}/actions")
    public ApiResponse<ResourceAdminAppService.ResourceDetail> detail(
            @PathVariable String resourceCode) {
        return ApiResponse.ok(appService.detail(resourceCode));
    }

    /** 给已启用资源追加动作，同时生成对应权限；动作已存在返回 409。 */
    @PostMapping(value = "/{resourceCode}/actions", consumes = "application/json")    public ApiResponse<ResourceAdminAppService.AppendActionsResult> appendActions(
            @PathVariable String resourceCode,
            @Valid @RequestBody AppendActionsRequest request) {
        return ApiResponse.ok(appService.appendActions(resourceCode,
                request.actions().stream()
                        .map(action -> new ResourceAdminAppService.ActionSpec(action.code(), action.name()))
                        .toList()));
    }

    /**
     * 软删资源（{@code is_active=false}）。
     *
     * <p>仍有生效中的 {@code role_permission} 引用时返回 409 {@code TS-RES-1002}，
     * {@code data.role_permission_count} 给出引用数。</p>
     */
    @DeleteMapping("/{resourceCode}")
    public ApiResponse<ResourceAdminAppService.ResourceDeleteResult> disable(
            @PathVariable String resourceCode) {
        return ApiResponse.ok(appService.disable(resourceCode));
    }

    public record CreateResourceRequest(
            @NotBlank String resourceCode,
            @NotBlank String resourceName,
            @NotEmpty List<@Valid ActionItem> actions) {
    }

    public record AppendActionsRequest(@NotEmpty List<@Valid ActionItem> actions) {
    }

    public record ActionItem(@NotBlank String code, @NotBlank String name) {
    }
}
