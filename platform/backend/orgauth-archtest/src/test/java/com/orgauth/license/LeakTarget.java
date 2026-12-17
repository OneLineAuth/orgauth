package com.orgauth.license;

/**
 * ArchUnit 反例用的商业包占位类。
 *
 * <p>刻意放在 {@code com.orgauth.license} 包：主规则按包名判定，不需要把真正的商业 jar
 * 拉进社区版构建；反例夹具依赖本类即可证明“核心引用商业包会红”。</p>
 */
public final class LeakTarget {
    private LeakTarget() {
    }
}
