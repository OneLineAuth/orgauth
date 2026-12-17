package com.orgauth.contract.change;

/**
 * 阻断 / 警告 / 提示项（契约 §4 的 blockings / warnings / infos 元素）。
 *
 * <p>字段与契约示例逐一对齐：{@code code / level / message / fix_hint}，
 * warnings 额外带 {@code acknowledged}（HR 是否已勾选"我已知悉"）。
 *
 * <p>code 是规则编号（R01-R16），不是错误码：它用于"命中了哪条规则"的对账，
 * 前端要能按它显示 B3 §5 的提示文案。用 String 而不是枚举，是因为规则表在 B3 里还在演进。
 */
public record ChangeIssue(
        /** 规则编号，如 R03 / R11 / R15 */
        String code,
        /** BLOCK / WARN / INFO */
        String level,
        String message,
        /** BLOCK 必填：怎么修。没有 fix_hint 的阻断项等于让 HR 干瞪眼。 */
        String fixHint,
        /** 仅 warnings 有意义；blockings / infos 为 null。 */
        Boolean acknowledged
) {
}
