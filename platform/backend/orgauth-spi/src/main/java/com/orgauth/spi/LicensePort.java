package com.orgauth.spi;

/**
 * 许可判定端口。
 *
 * <p>开源核心只依赖本接口：社区版由 {@code orgauth-common} 提供“无限制”实现，
 * 商业版提供带验签的实现。核心模块<b>不得</b>直接依赖任何许可实现类。</p>
 */
public interface LicensePort {

    /** 登录前判定：是否允许登录、是否只读、原因。 */
    LoginOutcome decideLogin(String tenantId, String partyId);

    /** 控制台展示用的许可状态。 */
    StatusView status();

    record LoginOutcome(boolean allowed, boolean readOnly, String reason) {
        public static LoginOutcome allow() { return new LoginOutcome(true, false, null); }
    }

    record StatusView(String mode, String expiresAt, int seatsUsed, int seatsLimit) {
        public static StatusView community() { return new StatusView("COMMUNITY", null, 0, 0); }
    }
}
