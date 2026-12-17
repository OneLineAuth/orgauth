package com.orgauth.spi.defaults;

import com.orgauth.spi.SubjectContext;
import com.orgauth.spi.SubjectRequest;
import com.orgauth.spi.SubjectResolver;

/**
 * 内置默认身份解析：<b>无扩展</b>。
 *
 * <p>返回 {@link SubjectContext#absent()}：内核沿用自己按
 * {@code acting_assignment_id / 双时态} 解析出的任职会话。默认实现<b>不复制</b>内核的
 * 身份解析逻辑——复制必然漂移，漂移就是两套身份语义。</p>
 */
public final class DefaultSubjectResolver implements SubjectResolver {

    @Override
    public SubjectContext resolve(SubjectRequest request) {
        return SubjectContext.none();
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
