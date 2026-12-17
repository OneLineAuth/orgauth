package com.example.isv.hidden;

/** 只存在于插件 B 的 jar 中；插件 A 的 loader 不得加载它。 */
public final class HiddenHelper {

    public String marker() {
        return "ONLY_IN_PLUGIN_B";
    }
}
