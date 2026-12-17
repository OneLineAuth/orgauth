package com.orgauth.authz.spi;

/**
 * 隔离闸门唯一放行口（ADR-015 D4 / I5）。
 *
 * <p><b>为什么需要这个类</b>：设计约束 G7 要求"判定主流程中 SPI 调用点位于隔离闸门之后"。
 * ArchUnit 只能检查类级依赖，检查不了方法体里的调用顺序。于是把顺序变成<b>类型约束</b>：
 * 调用 SPI 的唯一入口是 {@link PostIsolationGate#spi}，而 {@code PostIsolationGate} 只能由
 * 本类的 {@link #evaluate} 在闸门条件成立时产出（构造器包私有、工厂在包内）。
 * 没有闸门放行 → 拿不到入口 → 调不到 SPI。</p>
 *
 * <p><b>闸门条件与 ADR-015 D4/D5 逐条对应</b>：两单元必须都能解析；
 * 同单元直接放行；跨单元必须命中显式穿透授权。层级向上包含<b>不</b>产生穿透。</p>
 */
public final class IsolationGate {

    private IsolationGate() {
    }

    /**
     * 评估隔离闸门。
     *
     * <p>判定主流程必须在 ADR-015 的全部 DENY 分支<b>之后</b>调用本方法；
     * 本方法只回答"闸门是否放行"，不产生 DENY 文案（文案仍由判定层给出，保证既有错误语义不变）。</p>
     *
     * @param subjectIsolationUnitId  主体隔离单元；null = 无法解析
     * @param resourceIsolationUnitId 资源隔离单元；null = 无法解析
     * @param penetrationGrantId      实际命中的穿透授权 id；未命中为 null
     */
    public static PostIsolationGate evaluate(String subjectIsolationUnitId,
                                             String resourceIsolationUnitId,
                                             String penetrationGrantId) {
        boolean resolved = notBlank(subjectIsolationUnitId) && notBlank(resourceIsolationUnitId);
        boolean sameUnit = resolved && subjectIsolationUnitId.equals(resourceIsolationUnitId);
        boolean penetrated = resolved && notBlank(penetrationGrantId);
        return sameUnit || penetrated ? PostIsolationGate.granted() : PostIsolationGate.refused();
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
