package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.time.TimeParams;
import com.orgauth.contract.common.PageResult;
import com.orgauth.org.app.PositionAppService;
import com.orgauth.org.app.PositionImpactView;
import com.orgauth.org.app.PositionUnassignedAssignmentsView;
import com.orgauth.org.app.PositionView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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
 * 岗位管理 API（v1.6 / ADR-019）。
 *
 * <p>与角色管理共用 {@code role:update} 权限码：岗位的增改停本质上是在改变"谁会自动
 * 获得哪些授权"，与角色分配是同一类高风险写操作，因此不新增权限码，避免出现
 * "能给角色配岗位、却不能维护岗位"的权限缝隙。</p>
 *
 * <p>路由刻意使用 {@code /api/v1/positions}（不复用 {@code /imports/positions}）：
 * 导入是批量入口，管理是单条 CRUD，两者错误语义不同（导入按行提示、管理直接 4xx）。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/positions", produces = "application/json;charset=UTF-8")
public class PositionController {

    private final PositionAppService appService;

    public PositionController(PositionAppService appService) {
        this.appService = appService;
    }

    /** 岗位列表（分页）：编码 / 名称 / 所属组织 / 在岗人数 / 状态。支持 as_of / as_known_at。 */
    @GetMapping
    public ApiResponse<PageResult<PositionView>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(name = "org_unit_id", required = false) String orgUnitId,
            @RequestParam(name = "active_only", defaultValue = "false") boolean activeOnly,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(name = "as_of", required = false) String asOf,
            @RequestParam(name = "as_known_at", required = false) String asKnownAt) {
        return ApiResponse.ok(appService.page(keyword, orgUnitId, activeOnly, page, size,
                TimeParams.parseOptional(asOf), TimeParams.parseOptional(asKnownAt)));
    }

    /**
     * 启用中岗位下拉：按组织过滤。
     *
     * <p>入职/调岗/岗位授权弹窗都调这个入口；{@code org_unit_id} 为空时返回全部启用岗位
     * （用于"先选岗位再看组织"的场景）。</p>
     */
    @GetMapping("/enabled")
    public ApiResponse<List<PositionView>> enabled(
            @RequestParam(name = "org_unit_id", required = false) String orgUnitId) {
        return ApiResponse.ok(appService.enabled(orgUnitId));
    }

    /**
     * 无岗位在岗任职清单（只读，ADR-019 / 验收 #14）。
     *
     * <p>路径用 {@code /unassigned-assignments} 而不是 {@code /{positionId}/...}：
     * 它跨全部岗位，回答的是「有多少人没有岗位来源」，不是某个岗位的影响面。
     * 只读，沿用岗位管理的现有读权限。</p>
     */
    @GetMapping("/unassigned-assignments")
    public ApiResponse<PositionUnassignedAssignmentsView> unassignedAssignments() {
        return ApiResponse.ok(appService.unassignedAssignments());
    }

    @GetMapping("/{positionId}")
    public ApiResponse<PositionView> get(@PathVariable String positionId) {
        return ApiResponse.ok(appService.get(positionId));
    }

    /** 影响预览（只读）：在岗 N / 跨隔离单元 M / 空岗位 K / 岗位授权条数。 */
    @GetMapping("/{positionId}/impact")
    public ApiResponse<PositionImpactView> impact(@PathVariable String positionId) {
        return ApiResponse.ok(appService.impact(positionId));
    }

    @PostMapping(consumes = "application/json")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<PositionView> create(@Valid @RequestBody CreatePositionRequest request) {
        return ApiResponse.ok(appService.create(request.orgUnitId(), request.positionCode(),
                request.positionName(), request.jobFamily()));
    }

    /** 编辑：名称 / job_family；编码与所属组织写入即锁定，传变更值直接 400。 */
    @PutMapping(value = "/{positionId}", consumes = "application/json")
    public ApiResponse<PositionView> update(@PathVariable String positionId,
                                            @Valid @RequestBody UpdatePositionRequest request) {
        return ApiResponse.ok(appService.update(positionId, request.orgUnitId(),
                request.positionCode(), request.positionName(), request.jobFamily()));
    }

    /**
     * 停用（阻断式，P1）。
     *
     * <p>有在岗任职 → 409 {@code TS-ORG-1008}，{@code data.active_assignment_count} 给出人数；
     * 有 POSITION 授权 → 409 {@code TS-ORG-1009}。{@code force=true} 仅绕过在岗阻断，
     * 且必须由前端二次确认。</p>
     */
    @PostMapping("/{positionId}/disable")
    public ApiResponse<PositionView> disable(@PathVariable String positionId,
                                             @RequestBody(required = false) DisablePositionRequest request) {
        return ApiResponse.ok(appService.disable(positionId,
                request != null && Boolean.TRUE.equals(request.force())));
    }

    public record CreatePositionRequest(
            @NotBlank(message = "所属组织不能为空") String orgUnitId,
            @NotBlank(message = "岗位编码不能为空")
            @Size(max = 64, message = "岗位编码不能超过 64") String positionCode,
            @NotBlank(message = "岗位名称不能为空")
            @Size(max = 200, message = "岗位名称不能超过 200") String positionName,
            @Size(max = 64, message = "岗位序列不能超过 64") String jobFamily) {
    }

    public record UpdatePositionRequest(
            String orgUnitId,
            String positionCode,
            @NotBlank(message = "岗位名称不能为空")
            @Size(max = 200, message = "岗位名称不能超过 200") String positionName,
            @Size(max = 64, message = "岗位序列不能超过 64") String jobFamily) {
    }

    public record DisablePositionRequest(Boolean force) {
    }
}
