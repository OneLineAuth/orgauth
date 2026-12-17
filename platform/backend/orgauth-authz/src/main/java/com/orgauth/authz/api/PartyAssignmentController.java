package com.orgauth.authz.api;

import com.orgauth.authz.app.PartyAssignmentAppService;
import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.time.TimeParams;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 人员维度的任职查询：{@code GET /api/v1/parties/{partyId}/assignments}。
 *
 * <p>只读 authz 本地任职快照，供"给某人分配角色时选择其任职"使用。
 * 同时服务于 B-09 里此前标 PENDING 的 {@code /parties/{id}/assignments}。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/parties", produces = "application/json;charset=UTF-8")
public class PartyAssignmentController {

    private final PartyAssignmentAppService appService;

    public PartyAssignmentController(PartyAssignmentAppService appService) {
        this.appService = appService;
    }

    /**
     * @param asOf 可选业务时点；支持纯日期 {@code 2024-06-01}（按 UTC 当日零点解释）
     *             或带时区 ISO-8601。缺省为当前。返回相对该时点的 ACTIVE/ENDED 任职。
     *
     *             <p><b>为什么收 String 而不是 Instant：</b>前端时间轴只传日期。
     *             Spring 的 {@code Instant} 自动转换只认带时区的 ISO-8601，
     *             {@code asOf=2024-06-01} 会直接 400（{@code TS-COM-9001}），
     *             表现为"选了历史时点就报错"。统一走 {@link TimeParams} 解析，
     *             与 org-tree / org-assignments 的时点参数保持同一口径。</p>
     */
    @GetMapping("/{partyId}/assignments")
    public ApiResponse<PartyAssignmentAppService.PartyAssignmentsView> listAssignments(
            @PathVariable String partyId,
            @RequestParam(required = false) String asOf) {
        return ApiResponse.ok(appService.listAssignments(partyId, TimeParams.parseOptional(asOf)));
    }
}
