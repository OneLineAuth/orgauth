package com.orgauth.assign.api;

import com.orgauth.assign.app.PersonAppService;
import com.orgauth.assign.app.PersonTransferAppService;
import com.orgauth.assign.app.PersonTransferView;
import com.orgauth.assign.app.PersonView;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.time.TimeParams;
import com.orgauth.contract.common.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * 人员档案接口（V1.0 冻结）。
 *
 * <p>“入、转、调、离”四类操作都在这里收口：入职 {@code POST /persons}、
 * 调岗 {@code POST /persons/{id}/transfer}、离职 {@code POST /persons/{id}/offboard}。
 * 调岗不再需要调用方手工组合“结束旧任职 + 新建任职”——那正是最容易漏写审计、
 * 漏发 outbox、或把两条记录做成一条 UPDATE 的地方。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/persons", produces = "application/json;charset=UTF-8")
public class PersonController {

    private final PersonAppService appService;
    private final PersonTransferAppService transferService;

    public PersonController(PersonAppService appService, PersonTransferAppService transferService) {
        this.appService = appService;
        this.transferService = transferService;
    }

    /**
     * 人员分页列表：{@code GET /api/v1/persons?keyword=&page=1&size=20}。
     *
     * <p><b>这次是破坏性变更</b>：原来返回 {@code List}，现在返回契约 §0.1 的
     * {@code {items,total,page,size}}。5000 人规模下"返回全量数组 + 前端本地分页"
     * 等于每次翻页都拉全表，必须服务端分页。旧的按数组解析的调用方需改为读 {@code items}；
     * 仓库内所有前端调用方已在同一次改动里更新（见 frontend/src/api/person.ts）。</p>
     *
     * <p>参数归一在 app 层：{@code page} 缺省 1，{@code size} 缺省 20、上限 200。</p>
     */
    @GetMapping
    public ApiResponse<PageResult<PersonView>> list(
            @RequestParam(defaultValue = "") String keyword,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestParam(name = "as_of", required = false) String asOf,
            @RequestParam(name = "as_known_at", required = false) String asKnownAt) {
        // 时点三场景（与 org-tree / 详情接口一致）：都不传 → 当前；只传 as_of → 业务时点；
        // as_of + as_known_at → 审计举证。解析失败是 400 而不是 500。
        return ApiResponse.ok(appService.page(keyword, page, size,
                TimeParams.parseOptional(asOf), TimeParams.parseOptional(asKnownAt)));
    }

    @PostMapping(consumes = "application/json")
    public ApiResponse<PersonView> create(@Valid @RequestBody CreatePersonRequest request) {
        return ApiResponse.ok(appService.create(
                request.partyCode(), request.name(), request.orgUnitId(),
                request.positionId(), request.assignmentType(), request.effectiveFrom()));
    }

    @PutMapping(value = "/{partyId}", consumes = "application/json")
    public ApiResponse<PersonView> update(@PathVariable String partyId,
                                          @Valid @RequestBody UpdatePersonRequest request) {
        return ApiResponse.ok(appService.updateName(partyId, request.name()));
    }

    /**
     * 调岗：结束旧主职 + 新建任职（同一事务），并在提交后同步回填 authz 快照。
     *
     * <p>{@code effective_date} 支持 {@code 2025-06-01} 或完整 ISO-8601；缺省为当前时刻。
     * {@code keep_old_assignment=true} 表示兼职（旧任职不结束、新任职为 CONCURRENT）。</p>
     */
    @PostMapping("/{partyId}/transfer")
    public ApiResponse<PersonTransferView> transfer(@PathVariable String partyId,
                                                    @Valid @RequestBody TransferPersonRequest request) {
        // ADR-019 T3 / G12：position_id 不再是自由文本。旧字段 position_name 必须被拒，
        // 且文案要指向"请选择岗位"，而不是含糊的 400。
        if (request.positionName() != null && !request.positionName().isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "调岗不再接受 position_name 自由文本，请选择岗位（position_id）；"
                            + "岗位名称不能直接写入 position_id");
        }
        return ApiResponse.ok(transferService.transfer(
                partyId,
                request.targetOrgUnitId(),
                request.positionId(),
                TimeParams.parseOptional(request.effectiveDate()),
                Boolean.TRUE.equals(request.keepOldAssignment())));
    }

    @PostMapping("/{partyId}/offboard")
    public ApiResponse<PersonView> offboard(@PathVariable String partyId) {
        return ApiResponse.ok(appService.offboard(partyId));
    }

    public record CreatePersonRequest(
            @NotBlank(message = "人员编号不能为空")
            @Size(max = 64, message = "人员编号不能超过 64")
            String partyCode,
            @NotBlank(message = "姓名不能为空")
            @Size(max = 200, message = "姓名不能超过 200")
            String name,
            String orgUnitId,
            String positionId,
            String assignmentType,
            Instant effectiveFrom
    ) {
    }

    public record UpdatePersonRequest(
            @NotBlank(message = "姓名不能为空")
            @Size(max = 200, message = "姓名不能超过 200")
            String name
    ) {
    }

    /**
     * 调岗请求。
     *
     * <p><b>v1.6 起只收 {@code position_id}</b>（ADR-019 D5/T3）：岗位必须是 org 域
     * 真实存在、启用、且属于目标组织的岗位 ID，由写入侧守卫校验。
     * {@code position_name} 仅为识别旧客户端的字段保留：传了即 400，防止自由文本
     * 再次写进 {@code assignment.position_id}（伪外键口）。</p>
     */
    public record TransferPersonRequest(
            @NotBlank(message = "新部门不能为空")
            @Size(max = 32, message = "新部门 ID 不能超过 32")
            String targetOrgUnitId,
            @Size(max = 32, message = "岗位 ID 不能超过 32")
            String positionId,
            /** 旧字段：仅用于明确拒绝，不再落库。 */
            @Size(max = 32, message = "岗位名称不能超过 32")
            String positionName,
            String effectiveDate,
            Boolean keepOldAssignment
    ) {
    }
}
