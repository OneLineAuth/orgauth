package com.orgauth.org.api;

import com.orgauth.common.api.ApiResponse;
import com.orgauth.common.time.TimeParams;
import com.orgauth.org.app.OrgHierarchyAppService;
import com.orgauth.org.app.OrgTreeNodeView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 组织树与层级挂载接口。
 *
 * <p>按契约 §2，树接口返回<b>扁平节点列表</b>（不是嵌套 children），
 * 前端按 {@code parent_id} 自行建树——嵌套结构在万级节点下会撑爆响应体。</p>
 *
 * <p>不返回 {@code path}（ADR-009）：它是内部 ltree 索引结构，label 是 org_unit_id。</p>
 */
@RestController
@RequestMapping(value = "/api/v1", produces = "application/json;charset=UTF-8")
public class OrgTreeController {

    private final OrgHierarchyAppService appService;

    public OrgTreeController(OrgHierarchyAppService appService) {
        this.appService = appService;
    }

    /**
     * 组织树。parent_id 非空时只取直接下级（懒加载）。
     *
     * <p>时间轴三场景（与详情接口一致）：
     * 都不传 → 当前；只传 as_of → 业务时点；as_of + as_known_at → 审计举证。</p>
     */
    @GetMapping("/org-tree")
    public ApiResponse<Map<String, Object>> tree(
            @RequestParam("view_code") String viewCode,
            @RequestParam(value = "parent_id", required = false) String parentId,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(name = "as_of", required = false) String asOf,
            @RequestParam(name = "as_known_at", required = false) String asKnownAt) {
        Instant from = TimeParams.parseOptional(asOf);
        Instant knownAt = TimeParams.parseOptional(asKnownAt);
        // 无关键字时保持原调用形状（兼容既有测试替身与调用方）；有关键字才走搜索路径。
        List<OrgTreeNodeView> nodes = (keyword == null || keyword.isBlank())
                ? appService.listTree(viewCode, parentId, from, knownAt)
                : appService.listTree(viewCode, parentId, keyword, from, knownAt);
        return ApiResponse.ok(Map.of("nodes", nodes, "view_code", viewCode));
    }

    /** 把节点挂到视图树上；parent_id 为空表示作为该视图的根。 */
    @PostMapping(value = "/org-hierarchies", consumes = "application/json")
    public ApiResponse<OrgTreeNodeView> attach(@Valid @RequestBody AttachRequest request) {
        return ApiResponse.ok(appService.attach(
                request.viewCode(),
                request.parentId(),
                request.childId(),
                request.effectiveFrom() == null ? Instant.now() : request.effectiveFrom()));
    }

    public record AttachRequest(
            @NotBlank String viewCode,
            String parentId,
            @NotBlank String childId,
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant effectiveFrom
    ) {
    }
}
