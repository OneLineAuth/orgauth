package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.org.app.ChangeDetailDtos;
import com.orgauth.org.app.ChangeDetailQueryService;
import com.orgauth.org.app.ChangeDtos;
import com.orgauth.org.app.ChangeExecuteService;
import com.orgauth.org.app.ChangePreviewService;
import com.orgauth.org.app.ChangeQueryService;
import com.orgauth.org.app.ChangeRetryService;
import com.orgauth.org.app.ChangeRollbackService;
import com.orgauth.org.app.ChangeStaleQueryService;
import com.orgauth.org.app.ChangeSubmitService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 组织变更接口（Phase 2）。
 *
 * <p>五段式：预览（只读、幂等）→ 提交（落 PENDING 工单）→ 执行（真正改数据）→
 * 回滚（新工单，不改原工单状态）→ 列表查询。提交与执行是分开的两步：
 * 提交只是把事故变成一张待办，执行才动组织数据。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/org-changes", produces = "application/json;charset=UTF-8")
public class ChangeController {

    private final ChangePreviewService previewService;
    private final ChangeSubmitService submitService;
    private final ChangeExecuteService executeService;
    private final ChangeRollbackService rollbackService;
    private final ChangeQueryService queryService;
    private final ChangeDetailQueryService detailService;
    private final ChangeStaleQueryService staleService;
    private final ChangeRetryService retryService;

    public ChangeController(ChangePreviewService previewService, ChangeSubmitService submitService,
                            ChangeExecuteService executeService, ChangeRollbackService rollbackService,
                            ChangeQueryService queryService, ChangeDetailQueryService detailService,
                            ChangeStaleQueryService staleService, ChangeRetryService retryService) {
        this.previewService = previewService;
        this.submitService = submitService;
        this.executeService = executeService;
        this.rollbackService = rollbackService;
        this.queryService = queryService;
        this.detailService = detailService;
        this.staleService = staleService;
        this.retryService = retryService;
    }

    @PostMapping(value = "/preview", consumes = "application/json")
    public ApiResponse<ChangeDtos.PreviewResult> preview(@RequestBody ChangeDtos.PreviewRequest request) {
        return ApiResponse.ok(previewService.preview(request));
    }

    /**
     * 提交变更：落工单并进入 PENDING。
     *
     * <p><b>提交不等于执行</b>（契约 §5 / 裁决 Q7）：提交只是把事故变成一张待办，
     * 真正改动组织数据的是 {@code POST /org-changes/{id}/execute}。</p>
     */
    @PostMapping(consumes = "application/json")
    public ApiResponse<ChangeDtos.SubmitResult> submit(@RequestBody ChangeDtos.SubmitRequest request) {
        return ApiResponse.ok(submitService.submit(request));
    }

    /** 变更列表（G-18）。分页 + 可选状态过滤。 */
    @GetMapping
    public ApiResponse<ChangeQueryService.ChangePage> list(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(queryService.list(status, page, size));
    }

    /**
     * 变更详情 + 执行日志（G-18 的另一半，契约 `变更详情与执行日志_契约_v1.0.md`）。
     */
    @GetMapping("/{changeId}")
    public ApiResponse<ChangeDetailDtos.Detail> detail(@PathVariable String changeId) {
        return ApiResponse.ok(detailService.detail(changeId));
    }

    /** 24h 未物化告警清单（物化可靠性）。 */
    @GetMapping("/stale")
    public ApiResponse<java.util.List<ChangeStaleQueryService.StaleChange>> stale(
            @RequestParam(defaultValue = "24") int hours) {
        return ApiResponse.ok(staleService.load(
                com.orgauth.common.tenant.TenantContext.require(), hours));
    }

    /**
     * 人工重试物化：已生效但未落库的工单。
     * 与自动驱动器共用同一段物化逻辑，非 SPLIT 先认领租约。
     */
    @PostMapping("/{changeId}/retry-materialize")
    public ApiResponse<ChangeRetryService.Result> retryMaterialize(@PathVariable String changeId) {
        return ApiResponse.ok(retryService.retry(
                com.orgauth.common.tenant.TenantContext.require(), changeId));
    }

    /** 执行变更：PENDING → EXECUTING → EFFECTIVE（会真正改动组织数据）。 */
    @PostMapping(value = "/{changeId}/execute")
    public ApiResponse<ChangeDtos.ExecuteResult> execute(@PathVariable String changeId) {
        return ApiResponse.ok(executeService.execute(changeId));
    }

    /**
     * 生成回滚工单（不回滚原工单状态，见契约 §12）。
     *
     * @param changeId 原变更 ID（必须 EFFECTIVE）
     */
    @PostMapping(value = "/{changeId}/rollback", consumes = "application/json")
    public ApiResponse<ChangeDtos.SubmitResult> rollback(@PathVariable String changeId,
                                                         @RequestBody(required = false) RollbackRequest request) {
        String effectDate = request == null ? null : request.effectDate();
        return ApiResponse.ok(rollbackService.createRollback(changeId, effectDate));
    }

    public record RollbackRequest(String effectDate) {
    }
}
