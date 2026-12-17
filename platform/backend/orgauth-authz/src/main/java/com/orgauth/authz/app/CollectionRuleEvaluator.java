package com.orgauth.authz.app;

import com.orgauth.authz.infra.CollectionMapper;
import com.orgauth.authz.infra.CollectionRuleRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * 单条集合规则的求值器（ADR-016 D2）。
 *
 * <p><b>为什么单独一个 bean、且用 {@code REQUIRES_NEW}</b>：规则求值失败必须
 * 「该规则贡献 0 成员 + 版本 DEGRADED + 不回退上一版」。如果它在物化事务里直接抛错，
 * PostgreSQL 会把整个事务标记为 aborted，后续 INSERT 全部失败——「降级但仍生成新版本」
 * 就成了一句空话。放到独立只读事务里，失败只回滚这次求值，物化事务仍可继续。</p>
 *
 * <p><b>只读 authz 快照</b>：{@code authz_org_path_snapshot}；
 * 不出现 {@code orgauth_org.} / 不递归组织树、不回源（ADR-013 / TD-007）。</p>
 */
@Service
public class CollectionRuleEvaluator {

    static final String RULE_ORG_VIEW_SUBTREE = "ORG_VIEW_SUBTREE";
    static final String RULE_ORG_VIEW_DEPTH = "ORG_VIEW_DEPTH";

    private final CollectionMapper mapper;

    public CollectionRuleEvaluator(CollectionMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * @return 规则命中的 org_unit_id 列表（可能为空，空不是错误）
     * @throws RuntimeException 规则非法或快照缺失：由物化层捕获并降级，不拖垮整版
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<String> evaluate(String tenantId, CollectionRuleRow rule, Instant at) {
        if (rule == null) {
            throw new IllegalArgumentException("规则行不能为空");
        }
        String type = rule.getRuleType();
        Integer depth;
        if (RULE_ORG_VIEW_SUBTREE.equals(type)) {
            depth = null;
        } else if (RULE_ORG_VIEW_DEPTH.equals(type)) {
            depth = rule.getDepth();
            if (depth == null || depth < 1) {
                throw new IllegalArgumentException("ORG_VIEW_DEPTH 规则缺少合法 depth：" + rule.getRuleId());
            }
        } else {
            // 机制枚举之外的值只可能来自脏数据；降级而不是猜语义（ADR-014 R4）
            throw new IllegalArgumentException("未知规则类型：" + type);
        }

        String path = mapper.selectRuleRootPath(tenantId, rule.getViewId(), rule.getOrgUnitId(), at);
        if (path == null) {
            throw new IllegalStateException("规则起点在视图下不存在：rule=" + rule.getRuleId()
                    + " view=" + rule.getViewId() + " org=" + rule.getOrgUnitId());
        }
        List<String> ids = mapper.selectRuleSubtreeOrgUnitIds(tenantId, rule.getViewId(), path, depth, at);
        return ids == null ? List.of() : ids;
    }
}
