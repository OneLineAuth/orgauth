package com.orgauth.authz.app;

/** 判定量统计的对外模型：序列化后即 {@code [{week, client_id, decisions}]}。 */
public final class DecisionVolumeDtos {

    private DecisionVolumeDtos() {
    }

    /**
     * @param week     周起点（UTC 周一），格式 {@code yyyy-MM-dd}
     * @param clientId 调用方；{@code null} 表示未登记调用方（历史行/未配 Key），单独成行
     * @param decisions 该周该调用方的判定次数
     */
    public record Row(String week, String clientId, long decisions) {
    }
}
