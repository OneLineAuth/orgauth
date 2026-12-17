package com.orgauth.assign.api;

import com.orgauth.assign.app.AssignmentAppService;
import com.orgauth.assign.app.AssignmentView;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * 任职接口。
 *
 * <p><b>为什么请求体里的 assignment_type 是 String 而不是枚举</b>：
 * ArchUnit A7 规定 api 层不得依赖 domain，而枚举定义在 domain。
 * 这里用 String 接收，在 app 层做一次显式转换并给出可读错误。
 * 若直接把 domain 枚举塞进 controller，架构测试会红——这不是洁癖，
 * 是为了让"改领域模型"不会连锁震到外部契约。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/assignments", produces = "application/json;charset=UTF-8")
public class AssignmentController {

    private final AssignmentAppService appService;

    public AssignmentController(AssignmentAppService appService) {
        this.appService = appService;
    }

    @PostMapping(consumes = "application/json")
    public ApiResponse<AssignmentView> create(@Valid @RequestBody CreateAssignmentRequest request) {
        return ApiResponse.ok(appService.create(
                request.partyId(),
                request.orgUnitId(),
                request.positionId(),
                request.orgNature(),
                request.legalEntityId(),
                Boolean.TRUE.equals(request.primary()),
                request.assignmentType(),
                request.effectiveFrom() == null ? Instant.now() : request.effectiveFrom()));
    }

    @GetMapping("/{assignmentId}")
    public ApiResponse<AssignmentView> get(@PathVariable String assignmentId) {
        return ApiResponse.ok(appService.get(assignmentId));
    }

    /** 改岗：只允许业务可变列（岗位 / 法人 / 主职标记 / 任职类型）。 */
    @PutMapping(value = "/{assignmentId}", consumes = "application/json")
    public ApiResponse<AssignmentView> update(@PathVariable String assignmentId,
                                              @Valid @RequestBody UpdateAssignmentRequest request) {
        return ApiResponse.ok(appService.update(
                assignmentId,
                request.positionId(),
                request.legalEntityId(),
                Boolean.TRUE.equals(request.primary()),
                request.assignmentType(),
                request.effectiveFrom() == null ? Instant.now() : request.effectiveFrom()));
    }

    /** 结束任职（离职 / 调出）：只闭合 valid_to，不删除行。 */
    @PostMapping("/{assignmentId}/end")
    public ApiResponse<AssignmentView> end(@PathVariable String assignmentId,
                                           @RequestBody(required = false) EndAssignmentRequest request) {
        Instant effectiveFrom = (request == null || request.effectiveFrom() == null)
                ? Instant.now()
                : request.effectiveFrom();
        return ApiResponse.ok(appService.end(assignmentId, effectiveFrom));
    }

    /**
     * 建任职请求。
     *
     * <p>{@code orgNature} 默认 EMPLOYMENT：虚拟域不走 assignment（那是 org_membership 的职责）。</p>
     */
    public record CreateAssignmentRequest(
            @NotBlank String partyId,
            @NotBlank String orgUnitId,
            String positionId,
            String orgNature,
            String legalEntityId,
            @NotNull Boolean primary,
            @NotBlank String assignmentType,
            Instant effectiveFrom
    ) {
    }

    /** 改岗请求：不接受 org_unit_id（组织迁移走变更工单，见 Assignment#withBusinessChange）。 */
    public record UpdateAssignmentRequest(
            String positionId,
            String legalEntityId,
            @NotNull Boolean primary,
            @NotBlank String assignmentType,
            Instant effectiveFrom
    ) {
    }

    public record EndAssignmentRequest(Instant effectiveFrom) {
    }
}
