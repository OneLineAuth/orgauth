package com.orgauth.authz.demo;

import com.orgauth.authz.app.ToolHandler;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 演示用工具处理器：{@code mail.send}（四步编排 验收入口）。
 *
 * <p><b>只在 {@code demo} profile 下注册</b>：生产装配不含本类，因此
 * {@code /api/v1/ai/tools/mail.send/invoke} 在生产返回 {@code 404 TOOL_NOT_REGISTERED}
 * ——这是刻意的（演示处理器绝不能出现在生产）。</p>
 *
 * <p><b>它不发邮件</b>：只返回自增 {@code seq} 与回显参数。{@code seq} 是
 * "副作用只发生一次"的可观测证据：重放时回包里的 {@code seq} 与首次相同。</p>
 */
@Component
@Profile("demo")
public class DemoMailSendToolHandler implements ToolHandler {

    private final AtomicLong executed = new AtomicLong();

    @Override
    public String toolName() {
        return "mail.send";
    }

    @Override
    public Object invoke(InvocationContext ctx) {
        long seq = executed.incrementAndGet();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sent", true);
        result.put("seq", seq);
        result.put("tool", ctx.toolName());
        result.put("request_id", ctx.requestId());
        result.put("to", ctx.input() == null ? null : ctx.input().get("to"));
        return result;
    }

    public long executedCount() {
        return executed.get();
    }
}
