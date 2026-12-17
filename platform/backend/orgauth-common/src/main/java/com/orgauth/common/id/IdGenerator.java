package com.orgauth.common.id;

import com.orgauth.common.time.ClockProvider;

/**
 * 雪花 ID 生成器，输出字符串。
 *
 * <p>为什么返回 String 而不是 long：
 * ① 冻结包 §2.1 规定主键为 {@code VARCHAR(32)}，禁止自增；雪花是 19 位十进制数，
 *    大于 JS 的 Number.MAX_SAFE_INTEGER（2^53），如果 JSON 里出现裸数字，
 *    前端会静默丢精度 —— 这是 ID 类事故里最常见的一种。用字符串从源头消灭该问题。
 * ② 未来若换号段模式（如 NC 集成需要外部号段），接口不变。
 *
 * <p>结构：1 位符号 + 41 位毫秒时间戳 + 5 位数据中心 + 5 位机器 + 12 位序列。
 * 单节点单毫秒 4096 个，够用；时钟回拨时直接抛错而不是"睡过去"，
 * 因为静默等待会掩盖 NTP 配置问题，而重复 ID 是不可恢复的数据事故。
 */
public class IdGenerator {

    private static final long EPOCH = 1704067200000L; // 2024-01-01T00:00:00Z，项目起点
    private static final long WORKER_BITS = 5L;
    private static final long DATACENTER_BITS = 5L;
    private static final long SEQUENCE_BITS = 12L;

    private static final long MAX_WORKER_ID = ~(-1L << WORKER_BITS);
    private static final long MAX_DATACENTER_ID = ~(-1L << DATACENTER_BITS);
    private static final long SEQUENCE_MASK = ~(-1L << SEQUENCE_BITS);

    private static final long WORKER_SHIFT = SEQUENCE_BITS;
    private static final long DATACENTER_SHIFT = SEQUENCE_BITS + WORKER_BITS;
    private static final long TIMESTAMP_SHIFT = SEQUENCE_BITS + WORKER_BITS + DATACENTER_BITS;

    private final long workerId;
    private final long datacenterId;
    private final ClockProvider clock;

    private long lastTimestamp = -1L;
    private long sequence = 0L;

    public IdGenerator(ClockProvider clock, long workerId, long datacenterId) {
        if (workerId < 0 || workerId > MAX_WORKER_ID) {
            throw new IllegalArgumentException("workerId 必须在 0.." + MAX_WORKER_ID + " 之间");
        }
        if (datacenterId < 0 || datacenterId > MAX_DATACENTER_ID) {
            throw new IllegalArgumentException("datacenterId 必须在 0.." + MAX_DATACENTER_ID + " 之间");
        }
        this.clock = clock;
        this.workerId = workerId;
        this.datacenterId = datacenterId;
    }

    public synchronized String nextId() {
        long timestamp = clock.now().toEpochMilli();

        if (timestamp < lastTimestamp) {
            throw new IllegalStateException(
                    "检测到时钟回拨 " + (lastTimestamp - timestamp) + "ms，拒绝生成 ID（避免重复主键）");
        }

        if (timestamp == lastTimestamp) {
            sequence = (sequence + 1) & SEQUENCE_MASK;
            if (sequence == 0) {
                timestamp = waitUntilNextMillis(lastTimestamp);
            }
        } else {
            sequence = 0L;
        }

        lastTimestamp = timestamp;

        long id = ((timestamp - EPOCH) << TIMESTAMP_SHIFT)
                | (datacenterId << DATACENTER_SHIFT)
                | (workerId << WORKER_SHIFT)
                | sequence;
        return Long.toString(id);
    }

    private long waitUntilNextMillis(long last) {
        long timestamp = clock.now().toEpochMilli();
        while (timestamp <= last) {
            Thread.onSpinWait();
            timestamp = clock.now().toEpochMilli();
        }
        return timestamp;
    }
}
