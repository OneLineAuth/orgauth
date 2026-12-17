package com.orgauth.authz.api;

import com.orgauth.authz.app.VisibleOrgsService;
import com.orgauth.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** 可见组织子树：给列表页/下拉框用，避免业务系统自己解析 UNDER。 */
@RestController
@RequestMapping(value = "/api/v1", produces = "application/json;charset=UTF-8")
public class VisibleOrgsController {

    private final VisibleOrgsService service;

    public VisibleOrgsController(VisibleOrgsService service) {
        this.service = service;
    }

    /**
     * 可见组织列表。
     *
     * <p><b>{@code as_of} 是 AI 能力 新增的可选参数</b>：按"当时的组织/任职"取范围，
     * 用于回答"2026-06 那次拆分之前，这个人能看见哪些部门"。缺省 = 不传 = 与改造前完全一致
     * （两轴都取 now），因此存量调用方（36 个页面 / 已接入的业务系统）行为不变。</p>
     *
     * <p>为什么不把 {@code as_of} 直接塞进 Service 的 4 参重载一律调用：
     * 3 参重载是**存量契约**，保留"不传 as_of 就只走旧路径"这条显式分支，
     * 任何人读到这里都能看出"新参数没有偷偷改变旧行为"。</p>
     *
     * <p>格式为 ISO-8601（如 {@code 2026-06-01T00:00:00Z}）。格式非法由 Spring 抛
     * {@code MethodArgumentTypeMismatchException} → 全局处理器回 400 {@code TS-COM-9001}，
     * 并在 {@code data.invalid_fields} 指名 {@code as_of}；未来时间由 Service 拒绝。</p>
     */
    @GetMapping("/visible-orgs")
    public ApiResponse<VisibleOrgsService.Result> visible(
            @RequestParam("party_id") String partyId,
            @RequestParam("action") String action,
            @RequestParam(value = "view_code", defaultValue = "ADMIN") String viewCode,
            @RequestParam(value = "as_of", required = false) Instant asOf) {
        return ApiResponse.ok(asOf == null
                ? service.visible(partyId, action, viewCode)
                : service.visible(partyId, action, viewCode, asOf));
    }
}
