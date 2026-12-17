package com.acme.platform.infra;

/** 违规样例依赖的平台内部包占位类；ISV 插件不得引用。 */
public final class Secret {

    private Secret() {
    }

    public static String touch() {
        return "platform-internal";
    }
}
