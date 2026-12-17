package com.orgauth.contract.common;

import java.util.List;

/** 内部快照分页响应（TD-007 快照回填：assign/org → authz 回填）。 */
public record SnapshotPage<T>(List<T> rows, long total, int page, int size) {
}
