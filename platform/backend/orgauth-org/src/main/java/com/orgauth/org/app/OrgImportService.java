package com.orgauth.org.app;

import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.contract.org.CreateOrgUnitRequest;
import com.orgauth.org.infra.OrgImportBatchMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 组织 CSV 导入：预览只读，提交全量事务。
 *
 * <p>CSV 由前端解析成 rows；这里只做服务端校验和写库。
 * 组织按 parent_code 拓扑排序后创建并挂载；任一行失败整批回滚。</p>
 */
@Service
public class OrgImportService {

    private final OrgUnitAppService orgUnitService;
    private final OrgHierarchyAppService hierarchyService;
    private final AuditTrail auditTrail;
    private final IdGenerator idGenerator;
    private final OrgImportBatchMapper batchMapper;

    public OrgImportService(OrgUnitAppService orgUnitService,
                            OrgHierarchyAppService hierarchyService,
                            AuditTrail auditTrail,
                            IdGenerator idGenerator,
                            OrgImportBatchMapper batchMapper) {
        this.orgUnitService = orgUnitService;
        this.hierarchyService = hierarchyService;
        this.auditTrail = auditTrail;
        this.idGenerator = idGenerator;
        this.batchMapper = batchMapper;
    }

    public ImportOrgResult preview(List<ImportOrgRow> rows) {
        List<ImportRowResult> results = validate(rows);
        long ok = results.stream().filter(r -> "OK".equals(r.status())).count();
        return new ImportOrgResult(null, rows.size(), (int) ok, rows.size() - (int) ok, results);
    }

    @Transactional
    public ImportOrgResult commit(List<ImportOrgRow> rows, String fileName) {
        List<ImportRowResult> validated = validate(rows);
        if (validated.stream().anyMatch(r -> !"OK".equals(r.status()))) {
            return new ImportOrgResult(null, rows.size(), 0, rows.size(), validated);
        }

        String tenant = TenantContext.require();
        Map<String, ImportOrgRow> byCode = new LinkedHashMap<>();
        for (ImportOrgRow row : rows) byCode.put(row.orgCode().trim(), row);
        Map<String, String> idByCode = new HashMap<>();
        Map<String, String> existingIdByCode = new HashMap<>();
        for (ImportOrgRow row : rows) {
            String view = blank(row.viewCode()) ? "ADMIN" : row.viewCode().trim();
            try {
                hierarchyService.listTree(view, null)
                        .forEach(n -> existingIdByCode.put(n.orgCode(), n.orgUnitId()));
            } catch (Exception ignored) {
                // 视图不存在时由 create/attach 给出最终错误
            }
        }
        hierarchyService.listTree("ADMIN", null)
                .forEach(n -> existingIdByCode.put(n.orgCode(), n.orgUnitId()));
        List<ImportRowResult> done = new ArrayList<>();
        Set<String> processing = new HashSet<>();

        while (idByCode.size() < byCode.size()) {
            boolean progress = false;
            for (Map.Entry<String, ImportOrgRow> e : byCode.entrySet()) {
                if (idByCode.containsKey(e.getKey()) || processing.contains(e.getKey())) continue;
                ImportOrgRow row = e.getValue();
                String parentCode = blankToNull(row.parentCode());
                String parentId;
                if (parentCode == null) {
                    parentId = null;
                } else if (idByCode.containsKey(parentCode)) {
                    parentId = idByCode.get(parentCode);
                } else if (existingIdByCode.containsKey(parentCode)) {
                    parentId = existingIdByCode.get(parentCode);
                } else {
                    processing.add(e.getKey());
                    continue;
                }
                String viewCode = blank(row.viewCode()) ? "ADMIN" : row.viewCode().trim();
                String nature = blank(row.orgNature()) ? "EMPLOYMENT" : row.orgNature().trim();
                var created = orgUnitService.create(new CreateOrgUnitRequest(
                        row.orgCode().trim(), row.orgName().trim(), nature,
                        parentId, viewCode, null, null, null));
                hierarchyService.attach(viewCode, parentId, created.orgUnitId(), Instant.now());
                idByCode.put(e.getKey(), created.orgUnitId());
                done.add(new ImportRowResult(row.rowNo(), row.orgCode(), "OK", "已创建", created.orgUnitId()));
                progress = true;
            }
            if (!progress) break;
            processing.clear();
        }

        if (idByCode.size() != byCode.size()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "组织导入存在循环/无法排序的父子关系");
        }

        String batchId = idGenerator.nextId();
        Instant now = Instant.now();
        batchMapper.insertBatch(batchId, tenant, "ORG", rows.size(), idByCode.size(), 0,
                fileName, ActorContext.current(), now);
        for (ImportRowResult row : done) {
            batchMapper.insertRow(idGenerator.nextId(), batchId, tenant, row.rowNo(),
                    row.orgCode(), row.orgUnitId(), "OK", "已创建", now);
        }

        auditTrail.record("ORG_IMPORT", "ORG_UNIT", batchId, null, null,
                AuditTrail.diff("tenant", tenant, "rows", rows.size(), "created", idByCode.size()));
        return new ImportOrgResult(batchId, rows.size(), idByCode.size(), 0, done);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listBatches(int limit) {
        return batchMapper.listBatches(TenantContext.require(), Math.min(Math.max(limit, 1), 100));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listBatchRows(String batchId) {
        return batchMapper.listRows(TenantContext.require(), batchId);
    }

    /**
     * 组织回滚：只允许删除没有被任职、没有批次外子节点的导入节点。
     * 成功时删除层级和节点；批次置 ROLLED_BACK。
     */
    @Transactional
    public void rollback(String batchId) {
        String tenant = TenantContext.require();
        Map<String, Object> batch = batchMapper.findBatch(tenant, batchId);
        if (batch == null || !"COMMITTED".equals(String.valueOf(batch.get("status")))) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "导入批次不存在或已回滚");
        }
        List<Map<String, Object>> rows = batchMapper.listRows(tenant, batchId);
        List<String> ids = rows.stream()
                .map(r -> r.get("entity_id"))
                .filter(v -> v != null && !String.valueOf(v).isBlank())
                .map(String::valueOf)
                .toList();
        if (ids.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "导入批次没有可回滚节点");
        }
        if (batchMapper.countChildrenOutsideBatch(tenant, batchId) > 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "批次内组织已有批次外子节点，不能回滚");
        }
        if (batchMapper.countAssignmentsForBatch(tenant, batchId) > 0) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "批次内组织已有任职，不能回滚");
        }
        batchMapper.deleteHierarchy(tenant, ids);
        batchMapper.deleteOrgUnits(tenant, ids);
        batchMapper.markRolledBack(tenant, batchId, Instant.now());
        auditTrail.record("ORG_IMPORT_ROLLBACK", "ORG_UNIT", batchId, null, null,
                AuditTrail.diff("tenant", tenant, "deleted", ids.size()));
    }

    private List<ImportRowResult> validate(List<ImportOrgRow> rows) {
        List<ImportRowResult> out = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        Set<String> existingCodes = new HashSet<>();
        for (ImportOrgRow row : rows) {
            if (!blank(row.viewCode())) {
                try {
                    hierarchyService.listTree(row.viewCode().trim(), null).forEach(n -> existingCodes.add(n.orgCode()));
                } catch (Exception ignored) {
                    // 视图不存在由 create/attach 给出最终错误
                }
            }
        }
        hierarchyService.listTree("ADMIN", null).forEach(n -> existingCodes.add(n.orgCode()));

        for (ImportOrgRow row : rows) {
            String code = row.orgCode() == null ? "" : row.orgCode().trim();
            String name = row.orgName() == null ? "" : row.orgName().trim();
            String parent = blankToNull(row.parentCode());
            String status = "OK";
            String message = "";
            if (code.isEmpty()) {
                status = "ERROR"; message = "org_code 为空";
            } else if (name.isEmpty()) {
                status = "ERROR"; message = "org_name 为空";
            } else if (seen.containsKey(code)) {
                status = "ERROR"; message = "文件内 org_code 重复（首行 " + seen.get(code) + "）";
            } else if (existingCodes.contains(code)) {
                status = "ERROR"; message = "org_code 已存在";
            } else if (parent != null && !seen.containsKey(parent) && !existingCodes.contains(parent)) {
                status = "ERROR"; message = "parent_code 不存在（需在文件中先出现或已存在）";
            } else if (!blank(row.orgNature()) && !List.of("EMPLOYMENT", "VIRTUAL", "HYBRID").contains(row.orgNature().trim())) {
                status = "ERROR"; message = "org_nature 只能是 EMPLOYMENT/VIRTUAL/HYBRID";
            }
            if (status.equals("OK")) seen.put(code, row.rowNo());
            out.add(new ImportRowResult(row.rowNo(), row.orgCode(), status, message, null));
        }
        return out;
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    public record ImportOrgRow(int rowNo, String orgCode, String orgName,
                               String parentCode, String orgNature, String viewCode) {
    }

    public record ImportRowResult(int rowNo, String orgCode, String status, String message, String orgUnitId) {
    }

    public record ImportOrgResult(String batchId, int total, int valid, int invalid,
                                  List<ImportRowResult> rows) {
    }
}
