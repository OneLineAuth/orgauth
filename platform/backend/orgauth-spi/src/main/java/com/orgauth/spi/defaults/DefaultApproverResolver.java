package com.orgauth.spi.defaults;

import com.orgauth.spi.ApproverRequest;
import com.orgauth.spi.ApproverResolver;
import com.orgauth.spi.ApproverResult;

/**
 * 内置默认审批人解析：<b>无扩展</b>。
 *
 * <p>返回 {@link ApproverResult#absent()}：内核不追加任何审批人。
 * 注意它与 {@link ApproverResult#empty(String)} 的区别——后者是"算过，确实没有候选人"，
 * 前者是"本扩展点没参与"。把两者混同会让审计无法判断"扩展坏了"还是"业务上没人可批"。</p>
 */
public final class DefaultApproverResolver implements ApproverResolver {

    @Override
    public ApproverResult resolve(ApproverRequest request) {
        return ApproverResult.none();
    }

    @Override
    public int getOrder() {
        return Integer.MAX_VALUE;
    }

    @Override
    public boolean builtIn() {
        return true;
    }
}
