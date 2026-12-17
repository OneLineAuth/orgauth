package com.orgauth.contract.common;

import java.util.List;

/**
 * 分页结果 —— 契约 §0.1 冻结：
 * {@code { "items": [], "total": 0, "page": 1, "size": 20 }}。
 *
 * <p>为什么 size 不叫 page_size：契约写的是 size。这是细枝末节，但分页参数一旦前后端不一致，
 * 表现是"每页永远 20 条"这种查很久才发现的问题。以契约为准。
 */
public record PageResult<T>(
        List<T> items,
        long total,
        int page,
        int size
) {

    public static <T> PageResult<T> empty(int page, int size) {
        return new PageResult<>(List.of(), 0L, page, size);
    }
}
