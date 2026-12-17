package com.orgauth.authz.demo;

import com.orgauth.authz.app.ToolHandler;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 演示用"必失败"处理器：{@code mail.fail}（四步编排 验收 E4）。
 *
 * <p>存在的唯一理由：证明"执行抛异常"这一条路径——台账置 {@code FAILED}、回
 * {@code 500 TOOL_EXECUTION_FAILED}、**额度不退**（§5.4.9 已定为已知代价）。
 * 没有它，这条路径只能靠 mock，而 mock 证明不了"台账真的写成 FAILED"。</p>
 *
 * <p>同样只在 {@code demo} profile 注册，生产不可见。</p>
 */
@Component
@Profile("demo")
public class DemoMailFailToolHandler implements ToolHandler {

    @Override
    public String toolName() {
        return "mail.fail";
    }

    @Override
    public Object invoke(InvocationContext ctx) {
        throw new IllegalStateException("演示用必失败工具：" + Map.of(
                "request_id", ctx.requestId() == null ? "" : ctx.requestId()));
    }
}
