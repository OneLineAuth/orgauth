package com.orgauth.plugin;

/**
 * 单个插件加载失败。异常只在本插件范围内传播，{@link PluginManager} 会把它转成
 * {@link PluginLoadResult} 的一条拒载记录并继续加载下一个插件。
 */
public class PluginLoadException extends Exception {

    private final PluginFailure failure;

    public PluginLoadException(PluginFailure failure, String detail) {
        super(failure.name() + ": " + detail);
        this.failure = failure;
    }

    public PluginLoadException(PluginFailure failure, String detail, Throwable cause) {
        super(failure.name() + ": " + detail, cause);
        this.failure = failure;
    }

    public PluginFailure failure() {
        return failure;
    }
}
