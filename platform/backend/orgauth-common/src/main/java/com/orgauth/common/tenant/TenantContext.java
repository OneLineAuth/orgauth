package com.orgauth.common.tenant;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;

import java.util.function.Supplier;

/**
 * 租户上下文（线程级）。
 *
 * <p>为什么用 ThreadLocal 而不是把 tenantId 一路传参：
 * 传参会漏 —— 只要有一个人图快写了 {@code mapper.selectById(id)} 而不带 tenant，就跨租户了。
 * 把 tenantId 收进上下文后，"忘记传租户"这件事在物理上无法发生：SQL 的租户条件由
 * 基础设施层从上下文取（见 AbstractTemporalRepository），外加 PG RLS 兜底，形成双层防线。
 *
 * <p>虚拟线程注意：JDK21 的虚拟线程同样支持 ThreadLocal（不是必须用 ScopedValue），
 * 但请求结束必须 clear，池化线程复用会导致租户串号。清理责任在 web 过滤器（TODO，见 README）。
 */
public final class TenantContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private TenantContext() {
    }

    public static void set(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw BizException.of(KernelErrorCode.TENANT_MISSING);
        }
        CURRENT.set(tenantId);
    }

    /** 取当前租户；取不到直接抛（fail-closed），绝不返回 null 让后续逻辑"猜"。 */
    public static String require() {
        String tenantId = CURRENT.get();
        if (tenantId == null || tenantId.isBlank()) {
            throw BizException.of(KernelErrorCode.TENANT_MISSING);
        }
        return tenantId;
    }

    public static String peek() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 以指定租户执行一段逻辑，结束后恢复原上下文。
     * 用于系统 Job（状态翻转、对账）在同一线程内按租户循环处理。
     */
    public static <T> T runAs(String tenantId, Supplier<T> action) {
        String previous = CURRENT.get();
        try {
            set(tenantId);
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
