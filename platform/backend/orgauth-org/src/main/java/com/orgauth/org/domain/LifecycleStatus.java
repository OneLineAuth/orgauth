package com.orgauth.org.domain;

/**
 * 组织生命周期状态（仅 org_unit 有，冻结包 §2.3）。
 *
 * <p>它与 record_status 的区别必须讲清楚，否则会被当成重复字段：
 * <ul>
 *   <li>{@code record_status} 是**时态可见性**：这一行在时间轴上是否被取代（系统写）；</li>
 *   <li>{@code lifecycle_status} 是**业务状态**：这个组织本身是正常、冻结还是已撤销（变更工单写）。</li>
 * </ul>
 * 一个组织可以"处于 DISSOLVED 状态"又是"当前热行"，所以两者不能合并。
 *
 * <p>写入权限：仅变更执行器（{@link com.orgauth.common.temporal.WriteActor#CHANGE_EXECUTOR}），
 * 控制台 PATCH 接口不暴露该字段。
 */
public enum LifecycleStatus {

    NORMAL,
    FROZEN,
    DISSOLVED;

    public boolean isTerminated() {
        return this == DISSOLVED;
    }
}
