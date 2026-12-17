package com.orgauth.mcp;

/**
 * 到OrgAuth鉴权服务的传输（协议适配层的唯一出口）。
 *
 * <p><b>为什么把它抽成接口：</b>本模块的定位是"只做协议适配，不做任何授权逻辑"。
 * 把"发 HTTP"收敛到一个接口，就得到两个可检验的性质：
 * <ol>
 *   <li>工具实现里不可能出现"读授权表/算范围"——它只拿到 HTTP 状态码与响应体原文；</li>
 *   <li>契约测试可以塞一个桩实现，断言"转调前后的结构完全一致"，不需要真库真服务。</li>
 * </ol>
 *
 * <p>返回 {@link Response#status()} 为 {@code 0} 表示"连接层面失败"（超时/拒绝连接），
 * 与"HTTP 返回了 4xx/5xx"必须分开：前者要重试，后者是判定/请求的结论。
 */
public interface AuthzClient {

    /** GET（{@code pathAndQuery} 已含 query string）。 */
    Response get(String pathAndQuery);

    /** POST JSON（{@code jsonBody} 由调用方构造，本接口不改写、不校验）。 */
    Response post(String path, String jsonBody);

    /**
     * @param status HTTP 状态码；{@code 0} = 传输失败（未拿到响应）
     * @param body   响应体原文；传输失败时为 {@code null}
     */
    record Response(int status, String body) {

        public boolean transportFailed() {
            return status == 0;
        }
    }
}
