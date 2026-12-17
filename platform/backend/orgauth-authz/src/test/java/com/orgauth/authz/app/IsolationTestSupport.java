package com.orgauth.authz.app;

import com.orgauth.authz.infra.IsolationMapper;
import com.orgauth.authz.infra.IsolationUnitRow;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/**
 * ADR-015 隔离闸门的测试夹具。
 *
 * <p>存量用例关心的是"授权合成/时点/维度"，不是隔离；给它们一个
 * "主体与资源同单元"的默认夹具，保持原有断言不变。隔离本身的行为由
 * {@code AuthorizationIsolationGateTest} 单独覆盖。</p>
 */
final class IsolationTestSupport {

    private IsolationTestSupport() {
    }

    static IsolationUnitRow unit(String unitId) {
        return unit(unitId, "ROOT");
    }

    static IsolationUnitRow unit(String unitId, String path) {
        IsolationUnitRow row = new IsolationUnitRow();
        row.setIsolationUnitId(unitId);
        row.setIsolationPath(path);
        return row;
    }

    /** 任意 org_id 都解析到同一个单元 → 闸门放行，行为与引入隔离前一致。 */
    static void stubSameUnit(IsolationMapper mapper, String unitId) {
        lenient().when(mapper.selectCurrentIsolationUnit(anyString(), any()))
                .thenReturn(unit(unitId));
    }
}
