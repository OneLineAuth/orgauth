package com.orgauth.authz.api;

import com.orgauth.authz.app.CollectionAppService;
import com.orgauth.authz.app.CollectionDtos;
import com.orgauth.authz.app.CollectionMemberNameService;
import com.orgauth.common.api.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * 集合型授权对象管理面（ADR-016 §8）。
 *
 * <p><b>接口清单</b>：
 * <ul>
 *   <li>{@code POST /api/v1/collections}：只接受 code/name，出现 type/kind 等额外字段即 400；</li>
 *   <li>{@code GET /api/v1/collections}：列表（含 member_count / current_version）；</li>
 *   <li>{@code POST /api/v1/collections/{id}/members}：显式成员增删（闭合旧行 + 插新行，同事务）；</li>
 *   <li>{@code POST /api/v1/collections/{id}/rules}：规则（仅 ORG_VIEW_SUBTREE / ORG_VIEW_DEPTH）；</li>
 *   <li>{@code GET /api/v1/collections/{id}/members?version=}：带版本、按主体隔离单元过滤的展开。</li>
 * </ul>
 *
 * <p>展开接口要求 {@code party_id}（+ 可选 {@code assignment_id}）：服务端必须知道
 * 「以谁的身份看」，否则无法按可见单元过滤——不带主体上下文的展开等于跨单元泄露。</p>
 */
@RestController
@RequestMapping(value = "/api/v1/collections", produces = "application/json;charset=UTF-8")
public class CollectionController {

    private final CollectionAppService appService;
    private final CollectionMemberNameService memberNameService;

    public CollectionController(CollectionAppService appService,
                                CollectionMemberNameService memberNameService) {
        this.appService = appService;
        this.memberNameService = memberNameService;
    }

    /** 创建集合：{@code current_version=0}，不自动物化。 */
    @PostMapping(consumes = "application/json")
    public ApiResponse<CollectionDtos.CollectionView> create(
            @Valid @RequestBody CollectionDtos.CreateRequest request) {
        return ApiResponse.ok(appService.create(request));
    }

    @GetMapping
    public ApiResponse<List<CollectionDtos.CollectionView>> list() {
        return ApiResponse.ok(appService.list());
    }

    /** 集合详情：不存在返回 404（控制台详情抽屉的唯一数据源）。 */
    @GetMapping("/{collectionId}")
    public ApiResponse<CollectionDtos.CollectionDetail> detail(@PathVariable String collectionId) {
        return ApiResponse.ok(appService.detail(collectionId));
    }

    /**
     * 显式成员增删。body 形如
     * {@code {"add":["OU-1","OU-2"],"remove":["OU-3"]}}。
     */
    @PostMapping(value = "/{collectionId}/members", consumes = "application/json")
    public ApiResponse<CollectionDtos.MemberChangeResult> changeMembers(
            @PathVariable String collectionId,
            @Valid @RequestBody CollectionDtos.MemberChangeRequest request) {
        return ApiResponse.ok(appService.changeMembers(collectionId, request));
    }

    /**
     * 新增规则。body 形如
     * {@code {"rule_type":"ORG_VIEW_DEPTH","org_unit_id":"OU-1","view_id":"VIEW-1","depth":2}}；
     * 其它 rule_type 一律 400。
     */
    @PostMapping(value = "/{collectionId}/rules", consumes = "application/json")
    public ApiResponse<CollectionDtos.RuleResult> addRule(
            @PathVariable String collectionId,
            @Valid @RequestBody CollectionDtos.RuleRequest request) {
        return ApiResponse.ok(appService.addRule(collectionId, request));
    }

    /**
     * 展开成员：返回 {@code filtered_out_count}；{@code empty=true} 表示空结果而非「不过滤」。
     */
    @GetMapping("/{collectionId}/members")
    public ApiResponse<CollectionDtos.MemberPage> expandMembers(
            @PathVariable String collectionId,
            @RequestParam(required = false) Integer version,
            @RequestParam(name = "party_id", required = false) String partyId,
            @RequestParam(name = "assignment_id", required = false) String assignmentId,
            @RequestParam(name = "view_id", required = false) String viewId,
            @RequestParam(name = "as_of", required = false) Instant asOf,
            @RequestParam(name = "as_known_at", required = false) Instant asKnownAt) {
        return ApiResponse.ok(memberNameService.attachNames(
                appService.expandMembers(collectionId, version, partyId,
                        assignmentId, viewId, asOf, asKnownAt)));
    }
}
