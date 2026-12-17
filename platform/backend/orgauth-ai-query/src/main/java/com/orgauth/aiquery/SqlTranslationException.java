package com.orgauth.aiquery;

/**
 * 翻译失败（四步编排 问数 SDK，契约 §9.2）。
 *
 * <p><b>为什么用异常而不是"返回 null/空 SQL"</b>：翻译失败意味着"这条查询不该执行"。
 * 返回空串或 null 会被调用方当成"没有过滤条件"，直接变成全表查询——
 * 这正是 §9.2 要堵的泄漏入口。</p>
 *
 * <p>{@code reason} 使用 §7.1 登记的 {@code SQL_} 前缀，由调用方原样透传/记录。</p>
 */
public class SqlTranslationException extends RuntimeException {

    private final String reason;

    public SqlTranslationException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    /** §7.1 登记的 reason（如 {@code SQL_TRANSLATION_UNSUPPORTED}）。 */
    public String reason() {
        return reason;
    }
}
