package com.orgauth.contract.change;

import java.util.List;

/**
 * 影响预览响应 —— 对齐契约 §4 的"五段结构"：
 * {@code blockings[] / warnings[] / infos[] / summary / items[]}。
 *
 * <p><b>为什么分成三个数组而不是一个 issues[]</b>：
 * 阻断项和提示项在 UI 上的位置完全不同（blockings 决定"能不能提交"，infos 只是 ④ 段的补充说明）。
 * 合成一个数组会让前端每次都要 filter，且 filter 条件写错就会把 INFO 当成阻断。
 * 分数组 = 把"严重度"编码进结构，而不是编码进一个字符串字段。
 */
public record ChangePreviewResponse(
        List<ChangeIssue> blockings,
        List<ChangeIssue> warnings,
        List<ChangeIssue> infos,
        ChangeSummary summary,
        List<ChangeImpactItem> items
) {
}
