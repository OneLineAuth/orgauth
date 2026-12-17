package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.org.app.LegalEntityImportService;
import com.orgauth.org.app.OrgImportService;
import com.orgauth.org.app.PositionImportService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** CSV 导入：组织单元（预览 + 提交）。 */
@RestController
@RequestMapping(value = "/api/v1/imports", produces = "application/json;charset=UTF-8")
public class ImportController {

    private final OrgImportService orgImportService;
    private final LegalEntityImportService legalEntityImportService;
    private final PositionImportService positionImportService;

    public ImportController(OrgImportService orgImportService,
                            LegalEntityImportService legalEntityImportService,
                            PositionImportService positionImportService) {
        this.orgImportService = orgImportService;
        this.legalEntityImportService = legalEntityImportService;
        this.positionImportService = positionImportService;
    }

    @PostMapping(value = "/org-units/preview", consumes = "application/json")
    public ApiResponse<OrgImportService.ImportOrgResult> preview(
            @Valid @RequestBody ImportOrgRequest request) {
        return ApiResponse.ok(orgImportService.preview(request.rows()));
    }

    @PostMapping(value = "/org-units/commit", consumes = "application/json")
    public ApiResponse<OrgImportService.ImportOrgResult> commit(
            @Valid @RequestBody ImportOrgRequest request) {
        return ApiResponse.ok(orgImportService.commit(request.rows(), request.fileName()));
    }

    @GetMapping("/org-units/batches")
    public ApiResponse<List<Map<String, Object>>> batches(
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(orgImportService.listBatches(limit));
    }

    @GetMapping("/org-units/batches/{batchId}/rows")
    public ApiResponse<List<Map<String, Object>>> batchRows(@PathVariable String batchId) {
        return ApiResponse.ok(orgImportService.listBatchRows(batchId));
    }

    @PostMapping("/org-units/batches/{batchId}/rollback")
    public ApiResponse<Void> rollback(@PathVariable String batchId) {
        orgImportService.rollback(batchId);
        return ApiResponse.ok(null);
    }

    public record ImportOrgRequest(@NotEmpty List<OrgImportService.ImportOrgRow> rows,
                                   String fileName) {
    }

    @PostMapping(value = "/legal-entities/preview", consumes = "application/json")
    public ApiResponse<LegalEntityImportService.ImportResult> previewLegal(
            @Valid @RequestBody ImportLegalRequest request) {
        return ApiResponse.ok(legalEntityImportService.preview(request.rows()));
    }

    @PostMapping(value = "/legal-entities/commit", consumes = "application/json")
    public ApiResponse<LegalEntityImportService.ImportResult> commitLegal(
            @Valid @RequestBody ImportLegalRequest request) {
        return ApiResponse.ok(legalEntityImportService.commit(request.rows()));
    }

    @GetMapping("/legal-entities")
    public ApiResponse<List<Map<String, Object>>> legalEntities(
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(legalEntityImportService.list(limit));
    }

    @PostMapping("/legal-entities/batches/{batchId}/rollback")
    public ApiResponse<Void> rollbackLegal(@PathVariable String batchId) {
        legalEntityImportService.rollback(batchId);
        return ApiResponse.ok(null);
    }

    @PostMapping(value = "/positions/preview", consumes = "application/json")
    public ApiResponse<PositionImportService.ImportResult> previewPosition(
            @Valid @RequestBody ImportPositionRequest request) {
        return ApiResponse.ok(positionImportService.preview(request.rows()));
    }

    @PostMapping(value = "/positions/commit", consumes = "application/json")
    public ApiResponse<PositionImportService.ImportResult> commitPosition(
            @Valid @RequestBody ImportPositionRequest request) {
        return ApiResponse.ok(positionImportService.commit(request.rows()));
    }

    @GetMapping("/positions")
    public ApiResponse<List<Map<String, Object>>> positions(
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(positionImportService.list(limit));
    }

    @PostMapping("/positions/batches/{batchId}/rollback")
    public ApiResponse<Void> rollbackPosition(@PathVariable String batchId) {
        positionImportService.rollback(batchId);
        return ApiResponse.ok(null);
    }

    public record ImportLegalRequest(@NotEmpty List<LegalEntityImportService.ImportRow> rows) {
    }

    public record ImportPositionRequest(@NotEmpty List<PositionImportService.ImportRow> rows) {
    }
}
