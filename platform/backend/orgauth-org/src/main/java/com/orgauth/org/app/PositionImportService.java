package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.OrgImportBatchMapper;
import com.orgauth.org.infra.PositionImportMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 岗位 CSV 导入：org_code -> ADMIN 视图 org_unit_id，提交全量事务。 */
@Service
public class PositionImportService {

    private final PositionImportMapper mapper;
    private final OrgHierarchyAppService hierarchyService;
    private final AuditTrail auditTrail;
    private final IdGenerator idGenerator;
    private final OrgImportBatchMapper batchMapper;

    public PositionImportService(PositionImportMapper mapper, OrgHierarchyAppService hierarchyService,
                                 AuditTrail auditTrail, IdGenerator idGenerator, OrgImportBatchMapper batchMapper) {
        this.mapper = mapper;
        this.hierarchyService = hierarchyService;
        this.auditTrail = auditTrail;
        this.idGenerator = idGenerator;
        this.batchMapper = batchMapper;
    }

    public ImportResult preview(List<ImportRow> rows) {
        List<RowResult> results = validate(rows);
        int ok = (int) results.stream().filter(r -> "OK".equals(r.status())).count();
        return new ImportResult(null, rows.size(), ok, rows.size() - ok, results);
    }

    @Transactional
    public ImportResult commit(List<ImportRow> rows) {
        List<RowResult> validated = validate(rows);
        if (validated.stream().anyMatch(r -> !"OK".equals(r.status()))) {
            return new ImportResult(null, rows.size(), 0, rows.size(), validated);
        }
        String tenant = TenantContext.require();
        String operator = ActorContext.current();
        Instant now = Instant.now();
        String batchId = idGenerator.nextId();
        Map<String, String> orgIds = orgIds();
        List<RowResult> done = new ArrayList<>();
        for (ImportRow row : rows) {
            String id = idGenerator.nextId();
            mapper.insert(id, tenant, orgIds.get(row.orgCode().trim()), row.positionCode().trim(),
                    row.positionName().trim(), blank(row.jobFamily()) ? null : row.jobFamily().trim(),
                    operator, now);
            done.add(new RowResult(row.rowNo(), row.positionCode(), "OK", "已创建", id));
        }
        batchMapper.insertBatch(batchId, tenant, "POSITION", rows.size(), done.size(), 0,
                null, operator, now);
        for (RowResult row : done) {
            batchMapper.insertRow(idGenerator.nextId(), batchId, tenant, row.rowNo(),
                    row.positionCode(), row.positionId(), "OK", "已创建", now);
        }
        auditTrail.record("POSITION_IMPORT", "POSITION", batchId,
                null, null, AuditTrail.diff("tenant", tenant, "rows", rows.size()));
        return new ImportResult(batchId, rows.size(), done.size(), 0, done);
    }

    @Transactional
    public void rollback(String batchId) {
        String tenant = TenantContext.require();
        Map<String, Object> batch = batchMapper.findBatch(tenant, batchId);
        if (batch == null || !"COMMITTED".equals(String.valueOf(batch.get("status")))) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "导入批次不存在或已回滚");
        }
        List<String> ids = batchMapper.listRows(tenant, batchId).stream()
                .map(r -> r.get("entity_id"))
                .filter(v -> v != null && !String.valueOf(v).isBlank())
                .map(String::valueOf)
                .toList();
        if (ids.isEmpty()) throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "批次没有可回滚数据");
        if (mapper.countAssignmentRefs(tenant, ids) > 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "岗位已有任职引用，不能回滚");
        }
        mapper.deleteByIds(tenant, ids);
        batchMapper.markRolledBack(tenant, batchId, Instant.now());
        auditTrail.record("POSITION_IMPORT_ROLLBACK", "POSITION", batchId,
                null, null, AuditTrail.diff("tenant", tenant, "deleted", ids.size()));
    }

    @Transactional(readOnly = true)
    public List<java.util.Map<String, Object>> list(int limit) {
        return mapper.list(TenantContext.require(), Math.min(Math.max(limit, 1), 100));
    }

    private List<RowResult> validate(List<ImportRow> rows) {
        String tenant = TenantContext.require();
        Map<String, String> orgIds = orgIds();
        Set<String> codes = new HashSet<>();
        List<RowResult> out = new ArrayList<>();
        for (ImportRow row : rows) {
            String code = row.positionCode() == null ? "" : row.positionCode().trim();
            String name = row.positionName() == null ? "" : row.positionName().trim();
            String orgCode = row.orgCode() == null ? "" : row.orgCode().trim();
            String status = "OK";
            String message = "";
            if (code.isEmpty()) {
                status = "ERROR"; message = "position_code 为空";
            } else if (name.isEmpty()) {
                status = "ERROR"; message = "position_name 为空";
            } else if (codes.contains(code)) {
                status = "ERROR"; message = "文件内 position_code 重复";
            } else if (mapper.countCurrentByCode(tenant, code) > 0) {
                status = "ERROR"; message = "position_code 已存在";
            } else if (!orgIds.containsKey(orgCode)) {
                status = "ERROR"; message = "org_code 不存在";
            }
            if (status.equals("OK")) codes.add(code);
            out.add(new RowResult(row.rowNo(), code, status, message, null));
        }
        return out;
    }

    private Map<String, String> orgIds() {
        Map<String, String> map = new HashMap<>();
        hierarchyService.listTree("ADMIN", null).forEach(n -> map.put(n.orgCode(), n.orgUnitId()));
        return map;
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    public record ImportRow(int rowNo, String positionCode, String positionName,
                            String orgCode, String jobFamily) {
    }

    public record RowResult(int rowNo, String positionCode, String status, String message, String positionId) {
    }

    public record ImportResult(String batchId, int total, int valid, int invalid, List<RowResult> rows) {
    }
}
