package com.orgauth.common.error;

/**
 * 全局错误码契约。
 *
 * <p>为什么定义成接口而不是一个大枚举：错误码按服务分段（TS-ORG / TS-AUTHZ / TS-INT），
 * 各服务模块只应该"看得见自己那一段"的错误码。用接口 + 每服务一个枚举，
 * 编译期就能阻止 org 模块引用 authz 的错误码，比一张全局大表更好守边界。
 *
 * <p>编码规则：{@code TS-<SEG>-<4位数字>}。段内再分区间：
 * <ul>
 *   <li>1xxx：入参 / 查询窗口类错误（400 域）</li>
 *   <li>2xxx：时态写入 / 并发冲突类错误（409 域）</li>
 *   <li>3xxx：状态机 / 业务规则类错误</li>
 *   <li>9xxx：基础设施类错误</li>
 * </ul>
 */
public interface ErrorCode {

    /** 机器可读错误码，形如 {@code TS-ORG-2002}。 */
    String code();

    /** 面向调用方的一句话说明（中文可直接给前端展示）。 */
    String message();

    /** 建议的 HTTP 状态码，由 api 层统一映射。 */
    int httpStatus();
}
