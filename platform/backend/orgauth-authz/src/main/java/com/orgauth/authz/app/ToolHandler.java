package com.orgauth.authz.app;

import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具处理器 SPI（四步编排，契约 §9.1 与提示词 §三）。
 *
 * <p><b>为什么 v1 不转发任意 HTTP</b>：{@code tool_registry} 没有 {@code endpoint_url} 列。
 * 若为"转发"引入调用方传入的 URL，等于引入 SSRF（内网地址、云元数据端点）。
 * 因此 v1 的执行形态是"代码显式注册的处理器"，真实需要外发时再单独评审 URL 白名单。</p>
 */
public interface ToolHandler {

    /** 与 {@code tool_registry.tool_name} 对齐。 */
    String toolName();

    /** 执行工具；抛出的异常由调用方转成 FAILED 台账 + 500。 */
    Object invoke(InvocationContext ctx) throws Exception;

    /** 执行上下文：把判定/配额/请求信息原样交给处理器（不含租户内的敏感凭证）。 */
    record InvocationContext(String tenantId, String requestId, String toolName,
                             String principal, Map<String, Object> input,
                             Long quotaUsedAfter) {
    }
}
