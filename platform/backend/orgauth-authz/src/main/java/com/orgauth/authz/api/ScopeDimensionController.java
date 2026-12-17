package com.orgauth.authz.api;

import com.orgauth.authz.app.ScopeDimensionAppService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.contract.common.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 授权维度注册（T1 最小闭环）：列表 / 创建 / 停用。
 *
 * <p>控制层只做形状校验与参数收口；编码正则、view_code 存在性、唯一维度判定全部在
 * {@link ScopeDimensionAppService}（唯一收口，避免同一条规则写两份）。</p>
 *
 * <p><b>不预置任何口径</b>：接口不携带、也不写入任何具体口径示例数据，
 * 维度名称完全由租户提交（I2 不变式）。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/dimensions", produces = "application/json;charset=UTF-8")
public class ScopeDimensionController {

    private final ScopeDimensionAppService appService;

    public ScopeDimensionController(ScopeDimensionAppService appService) {
        this.appService = appService;
    }

    /**
     * 本租户维度列表（含停用），分页。
     *
     * @param page 从 1 开始，默认 1
     * @param size 默认 20，上限 100（服务层收口）
     */
    @GetMapping
    public ApiResponse<PageResult<ScopeDimensionAppService.DimensionListItem>> list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(appService.list(page, size));
    }

    /**
     * 注册维度：默认启用，不自动产生任何授权关系。
     *
     * <p>错误码：{@code view_code} 缺失 → 400 {@code TS-COM-9001}（{@code data.missing_fields=["view_code"]}）；
     * 编码不合 {@code ^[A-Z][A-Z0-9_]*$} → 400 {@code TS-COM-9001}；
     * 编码重复 → 409 {@code TS-DIM-1001}；{@code view_code} 不存在或已停用 →
     * 400 {@code TS-COM-9001}。</p>
     */
    @PostMapping(consumes = "application/json")
    public ApiResponse<ScopeDimensionAppService.DimensionCreateResult> create(
            @Valid @RequestBody CreateDimensionRequest request) {
        return ApiResponse.ok(appService.create(
                request.dimensionCode(), request.dimensionName(), request.viewCode()));
    }

    /**
     * 停用维度（软删，{@code is_active=false}）。
     *
     * <p>若该维度是当前<b>唯一</b>启用维度 → 409 {@code TS-DIM-1002}，
     * {@code data.active_dimension_count} 给出启用数，避免租户静默掉进 0 维分支。</p>
     */
    @PostMapping("/{dimensionCode}/disable")
    public ApiResponse<ScopeDimensionAppService.DimensionDisableResult> disable(
            @PathVariable String dimensionCode) {
        return ApiResponse.ok(appService.disable(dimensionCode));
    }

    /**
     * 创建请求。
     *
     * <p>{@code view_code} <b>必填</b>（评审 v1.1 #1 / T1 收敛）：维度必须绑定组织视图，
     * 否则判定侧没有可判定的可见集合，只能 DENY。表结构的 {@code view_id} 仍可 NULL
     * （V23 不变），约束只在本 API 层，避免再改迁移。
     */
    public record CreateDimensionRequest(
            @NotBlank String dimensionCode,
            @NotBlank String dimensionName,
            @NotBlank String viewCode) {
    }
}
