package com.orgauth.authz.infra;

/**
 * 一行维度定义（{@code orgauth_authz.scope_dimension} 的最小投影）。
 *
 * <p>只取解析所需的三个字段：编码（租户内唯一）、绑定的组织视图、是否启用。
 * {@code view_id} 可空（DDL 明确允许）：为空表示该维度未绑定视图，范围判定按现有
 * 全视图逻辑执行，而不是"没有视图就拒绝"——拒绝条件是维度不存在/停用，不是未绑视图。</p>
 */
public class ScopeDimensionRow {

    private String dimensionCode;
    private String viewId;
    private boolean active;

    public String getDimensionCode() {
        return dimensionCode;
    }

    public void setDimensionCode(String dimensionCode) {
        this.dimensionCode = dimensionCode;
    }

    public String getViewId() {
        return viewId;
    }

    public void setViewId(String viewId) {
        this.viewId = viewId;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }
}
