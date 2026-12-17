package com.acme.leak;

import com.orgauth.license.LeakTarget;

/**
 * P0-1 反例夹具：故意违反“核心不得依赖许可实现”，只用于证明 ArchUnit 规则能红。
 *
 * <p>包名刻意放在 {@code com.orgauth} 之外，主规则不会扫到它；反例测试单独导入。</p>
 */
public class LeakyLicenseFixture {

    @SuppressWarnings("unused")
    private LeakTarget leakTarget;
}
