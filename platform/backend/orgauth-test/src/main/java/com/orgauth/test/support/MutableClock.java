package com.orgauth.test.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 可拨动的测试时钟。
 *
 * <p>为什么不用 {@code Clock.fixed}：计划态翻转测试必须"先造一个未来生效的行，
 * 再把现在拨到生效日"。固定时钟做不到，而 sleep 到未来更不可能。
 * 这正是规范 §8.5 禁止业务代码直接 {@code now()} 的原因 —— 一旦时间可注入，
 * 这类跨时点场景就是普通的单元测试。
 *
 * <p>放在 orgauth-test 是为了让 4 个服务的时态测试共用同一套时间控制，
 * 避免每个服务各写一份"偷偷改了实现"的假时钟。
 */
public class MutableClock extends Clock {

    private final AtomicReference<Instant> instant;
    private final ZoneId zone;

    public MutableClock(Instant initial) {
        this(initial, ZoneOffset.UTC);
    }

    public MutableClock(Instant initial, ZoneId zone) {
        this.instant = new AtomicReference<>(initial);
        this.zone = zone;
    }

    public void setInstant(Instant newInstant) {
        instant.set(newInstant);
    }

    public void advanceSeconds(long seconds) {
        instant.updateAndGet(current -> current.plusSeconds(seconds));
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        return new MutableClock(instant.get(), newZone);
    }

    @Override
    public Instant instant() {
        return instant.get();
    }
}
