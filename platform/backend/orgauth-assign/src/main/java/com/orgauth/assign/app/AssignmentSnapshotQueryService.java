package com.orgauth.assign.app;

import com.orgauth.assign.infra.AssignmentMapper;
import com.orgauth.contract.assign.AssignmentSnapshotRow;
import com.orgauth.contract.common.SnapshotPage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 内部全量快照分页查询（TD-007 快照回填 回填用）。
 *
 * <p>只读；租户上下文由 Controller 在进入本方法前设置（RLS 切面在方法体之前读取）。</p>
 */
@Service
public class AssignmentSnapshotQueryService {

    private static final int MAX_PAGE_SIZE = 500;

    private final AssignmentMapper mapper;

    public AssignmentSnapshotQueryService(AssignmentMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public SnapshotPage<AssignmentSnapshotRow> page(String tenantId, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));
        long total = mapper.countAll(tenantId);
        var rows = mapper.selectSnapshotPage(tenantId, safePage * safeSize, safeSize)
                .stream()
                .map(AssignmentSnapshotPublisher::toRow)
                .toList();
        return new SnapshotPage<>(rows, total, safePage, safeSize);
    }
}
