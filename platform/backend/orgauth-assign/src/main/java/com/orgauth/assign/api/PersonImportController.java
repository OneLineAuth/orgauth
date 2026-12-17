package com.orgauth.assign.api;

import com.orgauth.assign.app.PersonImportService;
import com.orgauth.common.api.ApiResponse;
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

/** CSV 导入：人员（预览 + 提交）。 */
@RestController
@RequestMapping(value = "/api/v1/imports", produces = "application/json;charset=UTF-8")
public class PersonImportController {

    private final PersonImportService service;

    public PersonImportController(PersonImportService service) {
        this.service = service;
    }

    @PostMapping(value = "/persons/preview", consumes = "application/json")
    public ApiResponse<PersonImportService.ImportPersonResult> preview(
            @Valid @RequestBody ImportPersonRequest request) {
        return ApiResponse.ok(service.preview(request.rows()));
    }

    @PostMapping(value = "/persons/commit", consumes = "application/json")
    public ApiResponse<PersonImportService.ImportPersonResult> commit(
            @Valid @RequestBody ImportPersonRequest request) {
        return ApiResponse.ok(service.commit(request.rows(), request.fileName()));
    }

    @GetMapping("/persons/batches")
    public ApiResponse<List<Map<String, Object>>> batches(
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(service.listBatches(limit));
    }

    @GetMapping("/persons/batches/{batchId}/rows")
    public ApiResponse<List<Map<String, Object>>> batchRows(@PathVariable String batchId) {
        return ApiResponse.ok(service.listBatchRows(batchId));
    }

    @PostMapping("/persons/batches/{batchId}/rollback")
    public ApiResponse<Void> rollback(@PathVariable String batchId) {
        service.rollback(batchId);
        return ApiResponse.ok(null);
    }

    public record ImportPersonRequest(@NotEmpty List<PersonImportService.ImportPersonRow> rows,
                                      String fileName) {
    }
}
