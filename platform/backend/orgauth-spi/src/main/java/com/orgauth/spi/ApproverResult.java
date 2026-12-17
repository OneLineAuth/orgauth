package com.orgauth.spi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 审批人计算结果（ADR-014 E3）。
 *
 * <p><b>空列表不是拒绝</b>：它表示"按规则没有候选人"这一业务事实，调用方必须转人工兜底；
 * 而<b>降级</b>（异常 / 超时）是"算不出来"，同样返回空列表但等级不同——由框架在
 * {@code spi_used.degraded} 里留痕，调用方据此区分"业务上没人可批"与"扩展坏了"。</p>
 *
 * @param candidates 候选人（最多 {@code maxCandidates} 个）
 * @param basisTrace 计算依据的说明，进审计
 * @param absent     true = 本扩展点未参与（默认实现）
 */
public record ApproverResult(List<ApproverCandidate> candidates, String basisTrace, boolean absent) {

    public ApproverResult {
        List<ApproverCandidate> copy = new ArrayList<>();
        if (candidates != null) {
            for (ApproverCandidate candidate : candidates) {
                if (candidate != null) {
                    copy.add(candidate);
                }
            }
        }
        candidates = Collections.unmodifiableList(copy);
    }

    /** 未参与（默认实现）：内核不追加任何审批人。 */
    public static ApproverResult none() {
        return new ApproverResult(List.of(), "NO_EXTENSION", true);
    }

    /** 算出来但为空：业务事件，不是降级。 */
    public static ApproverResult empty(String basisTrace) {
        return new ApproverResult(List.of(), basisTrace, false);
    }

    /** 正常结果。 */
    public static ApproverResult of(List<ApproverCandidate> candidates, String basisTrace) {
        return new ApproverResult(candidates, basisTrace, false);
    }
}
