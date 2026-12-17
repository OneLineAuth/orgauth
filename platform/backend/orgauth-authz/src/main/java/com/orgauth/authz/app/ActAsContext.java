package com.orgauth.authz.app;

/**
 * 管理员代看（Act as）的请求级上下文。
 *
 * <p><b>与 ActorContext 的分工</b>：{@code ActorContext} 是"这次请求以谁的身份判定"，
 * 代看生效时它被改成目标人员；本类只保存"谁在代看、代看谁"这一对事实，供审计与
 * {@code /auth/me} 回显使用。<b>它不参与授权计算</b>——授权仍只按目标人员真实的
 * 任职/角色/范围策略求值，绝不把管理员权限叠加到目标身份上。</p>
 *
 * <p>ThreadLocal 必须与请求同生命周期清理，否则线程池复用会让下一个请求继承代看身份。</p>
 */
public final class ActAsContext {

    private static final ThreadLocal<ActAsSession> CURRENT = new ThreadLocal<>();

    private ActAsContext() {
    }

    public static void set(String adminPartyId, String targetPartyId) {
        if (adminPartyId == null || adminPartyId.isBlank()
                || targetPartyId == null || targetPartyId.isBlank()) {
            CURRENT.remove();
            return;
        }
        CURRENT.set(new ActAsSession(adminPartyId, targetPartyId));
    }

    /** 未启用代看时返回 null。 */
    public static ActAsSession current() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }

    public record ActAsSession(String adminPartyId, String targetPartyId) {
    }
}
