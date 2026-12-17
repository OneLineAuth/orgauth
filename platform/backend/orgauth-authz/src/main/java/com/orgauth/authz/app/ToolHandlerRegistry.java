package com.orgauth.authz.app;

import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具处理器注册表（四步编排）。
 *
 * <p><b>重复注册在启动期失败</b>：同一个 {@code tool_name} 有两个处理器，运行时选谁都不对，
 * 而且这种错误只在调用到那个工具时才暴露——必须在装配期就炸。</p>
 */
@Component
public class ToolHandlerRegistry {

    private final Map<String, ToolHandler> handlers;

    public ToolHandlerRegistry(List<ToolHandler> discovered) {
        Map<String, ToolHandler> map = new HashMap<>();
        if (discovered != null) {
            for (ToolHandler handler : discovered) {
                String name = handler == null ? null : handler.toolName();
                if (name == null || name.isBlank()) {
                    throw new IllegalStateException("ToolHandler 未声明 toolName：" + handler);
                }
                ToolHandler previous = map.put(name, handler);
                if (previous != null) {
                    // 装配期失败：运行时"选谁"都不对，且只会在调用该工具时才暴露
                    throw new IllegalStateException("同一 tool_name 注册了多个 ToolHandler："
                            + name + "（" + previous.getClass().getName() + " / "
                            + handler.getClass().getName() + "）");
                }
            }
        }
        this.handlers = Map.copyOf(map);
    }

    /** 没有处理器时返回 null（调用方按 404 TOOL_NOT_REGISTERED 处理）。 */
    public ToolHandler find(String toolName) {
        return handlers.get(toolName);
    }

    public int size() {
        return handlers.size();
    }
}
