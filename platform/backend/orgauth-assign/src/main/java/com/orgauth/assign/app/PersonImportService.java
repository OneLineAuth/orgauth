package com.orgauth.assign.app;

import com.orgauth.assign.infra.PersonImportBatchMapper;
import com.orgauth.assign.infra.PersonMapper;
import com.orgauth.assign.infra.PersonRow;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 人员 CSV 导入：预览只读，提交全量事务；组织由前端按 org_code 映射成 org_unit_id。 */
@Service
public class PersonImportService {

    private final PersonAppService personService;
    private final PersonMapper personMapper;
    private final AuditTrail auditTrail;
    private final IdGenerator idGenerator;
    private final PersonImportBatchMapper batchMapper;
    /** ADR-019 T3：CSV 用岗位编码解析 position_id，不自动建岗位。 */
    private final PositionReferenceGuard positionGuard;

    public PersonImportService(PersonAppService personService, PersonMapper personMapper,
                               AuditTrail auditTrail, IdGenerator idGenerator,
                               PersonImportBatchMapper batchMapper,
                               PositionReferenceGuard positionGuard) {
        this.personService = personService;
        this.personMapper = personMapper;
        this.auditTrail = auditTrail;
        this.idGenerator = idGenerator;
        this.batchMapper = batchMapper;
        this.positionGuard = positionGuard;
    }

    public ImportPersonResult preview(List<ImportPersonRow> rows) {
        List<ImportRowResult> results = validate(rows);
        int ok = (int) results.stream().filter(r -> "OK".equals(r.status())).count();
        return new ImportPersonResult(null, rows.size(), ok, rows.size() - ok, results);
    }

    @Transactional
    public ImportPersonResult commit(List<ImportPersonRow> rows, String fileName) {
        List<ImportRowResult> validated = validate(rows);
        if (validated.stream().anyMatch(r -> !"OK".equals(r.status()))) {
            return new ImportPersonResult(null, rows.size(), 0, rows.size(), validated);
        }
        String tenant = TenantContext.require();
        String batchId = idGenerator.nextId();
        Instant now = Instant.now();
        List<ImportRowResult> done = new ArrayList<>();
        for (ImportPersonRow row : rows) {
            String type = row.assignmentType() == null || row.assignmentType().isBlank()
                    ? "PRIMARY" : row.assignmentType().trim();
            // ADR-019 T3：岗位编码不存在/停用/跨组织 → 置空 + 行级提示，不中止整批。
            String positionId = row.hasOrg()
                    ? positionGuard.resolveByCodeForImport(TenantContext.require(),
                            row.orgUnitId(), row.positionCode())
                    : null;
            PersonView created = personService.create(row.partyCode(), row.name(),
                    row.orgUnitId(), positionId, type, Instant.now());
            String message = "已创建";
            if (row.hasOrg() && row.positionCode() != null && !row.positionCode().isBlank()) {
                String warning = positionGuard.explainImportMiss(
                        TenantContext.require(), row.orgUnitId(), row.positionCode());
                if (warning != null) {
                    message = message + "；" + warning;
                }
            }
            done.add(new ImportRowResult(row.rowNo(), row.partyCode(), "OK", message, created.partyId()));
        }
        batchMapper.insertBatch(batchId, tenant, rows.size(), done.size(), 0,
                fileName, ActorContext.current(), now);
        for (ImportRowResult row : done) {
            batchMapper.insertRow(idGenerator.nextId(), batchId, tenant, row.rowNo(),
                    row.partyCode(), row.partyId(), "OK", "已创建", now);
        }
        auditTrail.record("PERSON_IMPORT", "PARTY", batchId, null, null,
                AuditTrail.diff("tenant", tenant, "rows", rows.size(), "created", done.size()));
        return new ImportPersonResult(batchId, rows.size(), done.size(), 0, done);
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
     * 人员回滚：用 offboard 补偿（结束任职 + 停用档案），不硬删除，保留审计。
     */
    @Transactional
    public void rollback(String batchId) {
        String tenant = TenantContext.require();
        Map<String, Object> batch = batchMapper.findBatch(tenant, batchId);
        if (batch == null || !"COMMITTED".equals(String.valueOf(batch.get("status")))) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "导入批次不存在或已回滚");
        }
        List<Map<String, Object>> rows = batchMapper.listRows(tenant, batchId);
        for (Map<String, Object> row : rows) {
            Object id = row.get("entity_id");
            if (id != null && !String.valueOf(id).isBlank()) {
                String partyId = String.valueOf(id);
                PersonRow person = personMapper.find(tenant, partyId);
                // 幂等：已停用的人不再重复离职，避免重复回滚报错
                if (person != null && person.isActive()) {
                    personService.offboard(partyId);
                }
            }
        }
        batchMapper.markRolledBack(tenant, batchId, Instant.now());
        auditTrail.record("PERSON_IMPORT_ROLLBACK", "PARTY", batchId, null, null,
                AuditTrail.diff("tenant", tenant, "offboarded", rows.size()));
    }

    private List<ImportRowResult> validate(List<ImportPersonRow> rows) {
        String tenant = TenantContext.require();
        Set<String> current = new HashSet<>(personMapper.selectAllPartyCodes(tenant));
        Set<String> seen = new HashSet<>();
        List<ImportRowResult> out = new ArrayList<>();
        for (ImportPersonRow row : rows) {
            String code = row.partyCode() == null ? "" : row.partyCode().trim();
            String name = row.name() == null ? "" : row.name().trim();
            String status = "OK";
            String message = "";
            if (code.isEmpty()) { status = "ERROR"; message = "party_code 为空"; }
            else if (name.isEmpty()) { status = "ERROR"; message = "姓名不能为空"; }
            else if (seen.contains(code)) { status = "ERROR"; message = "文件内 party_code 重复"; }
            else if (current.contains(code)) { status = "ERROR"; message = "party_code 已存在"; }
            else if (row.hasOrg() && row.assignmentType() != null && !row.assignmentType().isBlank()
                    && !List.of("PRIMARY", "CONCURRENT", "SECONDMENT").contains(row.assignmentType().trim())) {
                status = "ERROR"; message = "assignment_type 只能是 PRIMARY/CONCURRENT/SECONDMENT";
            }
            // ADR-019 T3：未知/停用/跨组织的岗位编码不拖垮整批——行级提示 + position_id 置空。
            // 状态保持 OK（人仍可入职），让调用方在 rows[].message 看到原因。
            if (status.equals("OK") && row.hasOrg()
                    && row.positionCode() != null && !row.positionCode().isBlank()) {
                String warning = positionGuard.explainImportMiss(tenant, row.orgUnitId(), row.positionCode());
                if (warning != null) {
                    message = warning;
                }
            }
            if (status.equals("OK")) seen.add(code);
            out.add(new ImportRowResult(row.rowNo(), code, status, message, null));
        }
        return out;
    }

    public record ImportPersonRow(int rowNo, String partyCode, String name,
                                  String orgUnitId, String assignmentType,
                                  /** ADR-019 T3：岗位编码（不是 ID，也不是名称）。可空。 */
                                  String positionCode) {
        public boolean hasOrg() {
            return orgUnitId != null && !orgUnitId.isBlank();
        }
    }

    public record ImportRowResult(int rowNo, String partyCode, String status, String message, String partyId) {
    }

    public record ImportPersonResult(String batchId, int total, int valid, int invalid,
                                     List<ImportRowResult> rows) {
    }
}
