package com.orgauth.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ID 生成配置：worker/datacenter 必须全局唯一，否则会撞 ID。
 *
 * <p>生产上这两个值应来自环境变量或 Nacos 配置，而不是写在 yml 里写死 ——
 * 同一份镜像部署 3 个 pod，worker-id 都一样的话，雪花就退化成"按毫秒随机"。
 * 骨架阶段给默认值 1，仅为本地能起来；README 的 TODO 里列了"启动时校验唯一性"。
 */
@ConfigurationProperties(prefix = "orgauth.id")
public class IdProperties {

    private long workerId = 1L;
    private long datacenterId = 1L;

    public long getWorkerId() {
        return workerId;
    }

    public void setWorkerId(long workerId) {
        this.workerId = workerId;
    }

    public long getDatacenterId() {
        return datacenterId;
    }

    public void setDatacenterId(long datacenterId) {
        this.datacenterId = datacenterId;
    }
}
