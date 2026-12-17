package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.LegalEntityImportMapper;
import com.orgauth.org.infra.OrgImportBatchMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 法人主体 CSV 导入：预览只读，提交全量事务。 */
@Service
public class LegalEntityImportService {

    private final LegalEntityImportMapper mapper;
    private final AuditTrail auditTrail;
    private final IdGenerator idGenerator;
    private final OrgImportBatchMapper batchMapper;

    public LegalEntityImportService(LegalEntityImportMapper mapper, AuditTrail auditTrail,
                                    IdGenerator idGenerator, OrgImportBatchMapper batchMapper) {
        this.mapper = mapper;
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
        List<RowResult> done = new ArrayList<>();
        for (ImportRow row : rows) {
            String name = row.legalName().trim();
            String taxNo = blank(row.taxNo()) ? null : row.taxNo().trim();
            String id = idGenerator.nextId();
            mapper.insert(id, tenant, name, taxNo, operator, now);
            done.add(new RowResult(row.rowNo(), name, "OK", "已创建", id));
        }
        batchMapper.insertBatch(batchId, tenant, "LEGAL", rows.size(), done.size(), 0,
                null, operator, now);
        for (RowResult row : done) {
            batchMapper.insertRow(idGenerator.nextId(), batchId, tenant, row.rowNo(),
                    row.legalName(), row.legalEntityId(), "OK", "已创建", now);
        }
        auditTrail.record("LEGAL_ENTITY_IMPORT", "LEGAL_ENTITY", batchId,
                null, null, AuditTrail.diff("tenant", tenant, "rows", rows.size()));
        return new ImportResult(batchId, rows.size(), done.size(), 0, done);
    }

    @Transactional
    public void rollback(String batchId) {
        String tenant = TenantContext.require();
        java.util.Map<String, Object> batch = batchMapper.findBatch(tenant, batchId);
        if (batch == null || !"COMMITTED".equals(String.valueOf(batch.get("status")))) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "导入批次不存在或已回滚");
        }
        List<String> ids = batchMapper.listRows(tenant, batchId).stream()
                .map(r -> r.get("entity_id"))
                .filter(v -> v != null && !String.valueOf(v).isBlank())
                .map(String::valueOf)
                .toList();
        if (ids.isEmpty()) throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "批次没有可回滚数据");
        if (mapper.countOrgRefs(tenant, ids) > 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "法人主体已被组织引用，不能回滚");
        }
        mapper.deleteByIds(tenant, ids);
        batchMapper.markRolledBack(tenant, batchId, Instant.now());
        auditTrail.record("LEGAL_ENTITY_IMPORT_ROLLBACK", "LEGAL_ENTITY", batchId,
                null, null, AuditTrail.diff("tenant", tenant, "deleted", ids.size()));
    }

    @Transactional(readOnly = true)
    public List<java.util.Map<String, Object>> list(int limit) {
        return mapper.list(TenantContext.require(), Math.min(Math.max(limit, 1), 100));
    }

    private List<RowResult> validate(List<ImportRow> rows) {
        String tenant = TenantContext.require();
        Set<String> names = new HashSet<>();
        Set<String> taxes = new HashSet<>();
        List<RowResult> out = new ArrayList<>();
        for (ImportRow row : rows) {
            String name = row.legalName() == null ? "" : row.legalName().trim();
            String taxNo = blank(row.taxNo()) ? "" : row.taxNo().trim();
            String status = "OK";
            String message = "";
            if (name.isEmpty()) {
                status = "ERROR"; message = "legal_name 为空";
            } else if (names.contains(name)) {
                status = "ERROR"; message = "文件内 legal_name 重复";
            } else if (mapper.countByName(tenant, name) > 0) {
                status = "ERROR"; message = "法人主体已存在";
            } else if (!taxNo.isEmpty() && (taxes.contains(taxNo) || mapper.countByTaxNo(tenant, taxNo) > 0)) {
                status = "ERROR"; message = "tax_no 重复";
            }
            if (status.equals("OK")) {
                names.add(name);
                if (!taxNo.isEmpty()) taxes.add(taxNo);
            }
            out.add(new RowResult(row.rowNo(), name, status, message, null));
        }
        return out;
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    public record ImportRow(int rowNo, String legalName, String taxNo) {
    }

    public record RowResult(int rowNo, String legalName, String status, String message, String legalEntityId) {
    }

    public record ImportResult(String batchId, int total, int valid, int invalid, List<RowResult> rows) {
    }
}
