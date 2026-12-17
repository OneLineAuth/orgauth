package com.orgauth.common.temporal;

/**
 * 写入者身份：决定"system-only 列"能不能被改。
 *
 * <p>为什么需要它：冻结包 §3.1 的列可变性矩阵里，有三类列：
 * 业务可变列（谁都能改，但产生新版本）、仅系统可写列（record_status / lifecycle_status / org_nature）、
 * 永不可变列（org_code / tenant_id）。
 * 只靠"代码里不写 UPDATE"是守不住的 —— 三个月后总有人加一个维护接口。
 * 把 actor 显式建模后，守卫可以在运行期拒绝越权写入，而不依赖 Review 是否记得。
 */
public enum WriteActor {

    /** 控制台 / 开放 API 的业务写入。 */
    BUSINESS_API(false),

    /** 变更工单执行器：可以在执行时改写 lifecycle_status / legal_entity_id 等系统列。 */
    CHANGE_EXECUTOR(true),

    /** 定时任务：计划态翻转、对账。 */
    SYSTEM_JOB(true);

    private final boolean system;

    WriteActor(boolean system) {
        this.system = system;
    }

    public boolean isSystem() {
        return system;
    }
}
