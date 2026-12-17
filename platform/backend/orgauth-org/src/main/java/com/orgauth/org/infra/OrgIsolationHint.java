package com.orgauth.org.infra;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * ADR-015 D2 父归属继承的会话级提示（V26）。
 *
 * <p><b>为什么需要它：</b>org_unit 没有 parent_id，父子关系在 org_hierarchy；
 * 服务的创建顺序是“先插 org_unit、后 attach 到 org_hierarchy”。BEFORE INSERT
 * 触发器在插入瞬间看不到尚未写入的父关系，因此需要在插入前把父节点通过
 * {@code set_config('app.creating_parent_org_id', <parent>, true)} 传进去。</p>
 *
 * <p><b>为什么是 {@code true}（SET LOCAL 语义）：</b>HikariCP 连接会复用，
 * 会话级 GUC 会串到下一个请求；第三个参数 true 让设置只在本事务内生效，
 * 提交/回滚自动失效，与 {@code TenantRlsInterceptor} 的租户口径一致。</p>
 *
 * <p><b>边界：</b>本类只设置 GUC，不写 {@code org_isolation_membership}。
 * 归属仍然只由 {@code tg_org_unit_default_isolation} 触发器写入（唯一写入路径）。</p>
 */
@Component
public class OrgIsolationHint {

    /** 必须与 V26 触发器里的 current_setting 名称完全一致。 */
    static final String SETTING = "app.creating_parent_org_id";

    private static final String SET_PARENT_SQL =
            "SELECT set_config('" + SETTING + "', ?, true)";
    private static final String CLEAR_SQL =
            "SELECT set_config('" + SETTING + "', '', true)";

    private final JdbcTemplate jdbcTemplate;

    public OrgIsolationHint(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 在插入子节点前设置父节点提示；传空表示无父节点。 */
    public void setParent(String parentOrgUnitId) {
        if (parentOrgUnitId == null || parentOrgUnitId.isBlank()) {
            clear();
            return;
        }
        jdbcTemplate.queryForObject(SET_PARENT_SQL, String.class, parentOrgUnitId);
    }

    /** 插入完成后清空提示，避免同一事务后续插入误继承。 */
    public void clear() {
        jdbcTemplate.queryForObject(CLEAR_SQL, String.class);
    }
}
