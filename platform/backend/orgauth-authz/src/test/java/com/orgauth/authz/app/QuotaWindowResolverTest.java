package com.orgauth.authz.app;

import com.orgauth.authz.infra.QuotaMapper;
import com.orgauth.authz.infra.QuotaRows;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 配额规则四级解析（契约 §5.4.1 v2.12）。
 *
 * <p>核心不是"能找到一条规则"，而是**顺序**：主体优先于工具、同主体下越具体越优先。
 * 顺序错了不会报错，只会悄悄换一条 limit 生效——这类缺陷只有断言"命中级别"能抓住。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class QuotaWindowResolverTest {

    private static final String TENANT = "T-Q";
    private static final String PRINCIPAL = "P-AGENT1";
    private static final String ACTION = "tool:call";
    private static final String TOOL = "mail.send";
    private static final String DAY = QuotaWindow.DAY;
    private static final String MONTH = QuotaWindow.MONTH;

    @Mock private QuotaMapper quotaMapper;

    private QuotaWindowResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new QuotaWindowResolver(quotaMapper);
    }

    @Test
    @DisplayName("级 1 存在 → 命中 (principal, tool)，不查更低级")
    void level1PrincipalTool() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, TOOL, DAY))
                .thenReturn(policy(1, TOOL));

        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, null);

        assertTrue(r.found());
        assertEquals(DAY, r.windowKind());
        assertEquals(QuotaWindowResolver.LEVEL_PRINCIPAL_TOOL, r.level());
        // 级 1 命中后，**同一窗口内**不得再查更低级（MONTH 仍会被扫，但那是窗口顺序，不是降级）
        verify(quotaMapper, never()).selectPolicyExact(any(), any(), any(), eq(""), eq(DAY));
        verify(quotaMapper, never()).selectPolicyDefault(any(), any(), any(), eq(DAY));
    }

    @Test
    @DisplayName("级 2 存在（principal, ''）→ 命中主体的按动作汇总")
    void level2PrincipalActionSummary() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, "", DAY))
                .thenReturn(policy(2, ""));

        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, null);

        assertEquals(QuotaWindowResolver.LEVEL_PRINCIPAL_ACTION, r.level());
        assertEquals(2, r.policy().getLimitAmount());
        // 主体汇总优先于"共享的工具规则"：不能因为级 3 更具体就跳到级 3
        verify(quotaMapper, never()).selectPolicyDefault(any(), any(), any(), eq(DAY));
    }

    @Test
    @DisplayName("级 3 存在（NULL, tool）→ 命中共享的工具规则")
    void level3SharedTool() {
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, TOOL, DAY))
                .thenReturn(policy(3, TOOL));

        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, null);

        assertEquals(QuotaWindowResolver.LEVEL_SHARED_TOOL, r.level());
        assertEquals(3, r.policy().getLimitAmount());
        assertTrue(r.policy().isDefaultRule(), "共享规则要被标成 defaultRule，便于审计解释");
    }

    @Test
    @DisplayName("级 4 存在（NULL, ''）→ 命中共享的按动作汇总")
    void level4SharedActionSummary() {
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, "", DAY))
                .thenReturn(policy(4, ""));

        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, null);

        assertEquals(QuotaWindowResolver.LEVEL_SHARED_ACTION, r.level());
        assertEquals(4, r.policy().getLimitAmount());
    }

    @Test
    @DisplayName("级 1 与级 4 同时存在 → **级 1**（主体+工具 > 通用汇总）")
    void level1BeatsLevel4() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, TOOL, DAY))
                .thenReturn(policy(100, TOOL));
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, "", DAY))
                .thenReturn(policy(1, ""));

        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, null);

        assertEquals(QuotaWindowResolver.LEVEL_PRINCIPAL_TOOL, r.level());
        assertEquals(100, r.policy().getLimitAmount(), "不能用通用汇总的 1 顶掉主体专属的 100");
    }

    @Test
    @DisplayName("四级都没有 → 未命中（/check 无 quota 不 DENY；consume 409）")
    void noneMatched() {
        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, null);

        assertFalse(r.found());
        assertNull(r.windowKind());
        assertNull(r.policy());
        assertEquals(QuotaWindowResolver.LEVEL_NONE, r.level());
    }

    @Test
    @DisplayName("显式给出窗口类型：只查该窗口；无 policy 也不回退到另一个窗口")
    void explicitKindDoesNotFallBack() {
        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, DAY);

        assertEquals(DAY, r.windowKind());
        assertNull(r.policy(), "显式 DAY 无配置时必须报 NOT_CONFIGURED，不能偷偷用 MONTH");
        assertFalse(r.found());
        verify(quotaMapper, never()).selectPolicyExact(any(), any(), any(), any(), eq(MONTH));
        verify(quotaMapper, never()).selectPolicyDefault(any(), any(), any(), eq(MONTH));
    }

    @Test
    @DisplayName("工具为空串（本身就是汇总键）：每个主体维度只查一次，不重复查库")
    void emptyToolDoesNotQueryTwice() {
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, "", DAY))
                .thenReturn(policy(9, ""));

        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, "", null);

        assertEquals(QuotaWindowResolver.LEVEL_PRINCIPAL_TOOL, r.level());
        assertEquals(9, r.policy().getLimitAmount());
        // (principal,'') 与 (principal,'') 是同一个键：只允许查一次（同窗口内不重复）
        verify(quotaMapper).selectPolicyExact(TENANT, PRINCIPAL, ACTION, "", DAY);
        verify(quotaMapper, never()).selectPolicyDefault(any(), any(), any(), eq(DAY));
    }

    @Test
    @DisplayName("窗口固定 DAY > MONTH：即使 DAY 命中低级规则、MONTH 命中高级规则，仍取 DAY")
    void windowOrderBeatsRuleLevel() {
        // DAY 只有级 4 的共享汇总；MONTH 有级 1 的主体+工具专属
        when(quotaMapper.selectPolicyDefault(TENANT, ACTION, "", DAY)).thenReturn(policy(4, ""));
        when(quotaMapper.selectPolicyExact(TENANT, PRINCIPAL, ACTION, TOOL, MONTH))
                .thenReturn(policy(30, TOOL));

        QuotaWindowResolver.Resolution r = resolver.resolve(TENANT, PRINCIPAL, ACTION, TOOL, null);

        assertEquals(DAY, r.windowKind(), "窗口顺序是 §5.4.10 的固定规则，不受规则级别影响");
        assertEquals(QuotaWindowResolver.LEVEL_SHARED_ACTION, r.level());
        assertEquals(4, r.policy().getLimitAmount());
        assertTrue(r.ambiguous(), "DAY 与 MONTH 都有配置 → 只标记 ambiguous，不合并、不取更严");
    }

    private static QuotaRows.Policy policy(long limit, String toolName) {
        QuotaRows.Policy policy = new QuotaRows.Policy();
        policy.setQuotaPolicyId("QP-" + limit);
        policy.setActionCode(ACTION);
        policy.setToolName(toolName);
        policy.setWindowKind(DAY);
        policy.setLimitAmount(limit);
        return policy;
    }
}
