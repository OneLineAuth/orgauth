package com.orgauth.org.app;

import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.ChangeEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 变更列表查询（G-18：契约 §8 的"变更列表"，后端先落地）。
 *
 * <p><b>change_no 仍然是派生的</b>：DDL 里 {@code org_change_event} 没有 change_no 列
 * （已记入待还技术债）。这里按 {@code CHG-<生效日>-<ID后6位>} 现场生成，
 * 与提交接口返回的规则保持一致——**两处生成规则必须同源**，否则用户提交时看到一个号、
 * 列表里看到另一个号。</p>
 */
@Service
public class ChangeQueryService {

    private final ChangeEventMapper mapper;

    public ChangeQueryService(ChangeEventMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public ChangePage list(String status, int page, int size) {
        String tenantId = TenantContext.require();
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 200);

        int total = mapper.countChanges(tenantId, status);
        List<Map<String, Object>> rows = mapper.selectChangePage(
                tenantId, status, (safePage - 1) * safeSize, safeSize);

        List<ChangeRow> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            String changeId = str(row, "changeId");
            String effectDate = str(row, "effectDate");
            // 单号现在**读库里的值**，不再现场派生 —— 派生有两个隐患：
            // 规则一旦在提交与列表两处漂移，同一个工单会显示两个号；而且派生值无法用于检索。
            String changeNo = str(row, "changeNo");
            if (changeNo == null) {
                // 兜底会让"没写进去"看起来正常，所以必须留痕：
                // 正常情况下 change_no 在提交/回滚时就已落库，读到 NULL 说明有代码路径漏写了。
                org.slf4j.LoggerFactory.getLogger(ChangeQueryService.class)
                        .warn("变更单号缺失，已降级为派生值 change_id={}（说明写入路径漏了 change_no）", changeId);
                changeNo = deriveChangeNo(changeId, effectDate);
            }
            items.add(new ChangeRow(
                    changeId,
                    changeNo != null ? changeNo : deriveChangeNo(changeId, effectDate),
                    str(row, "changeType"),
                    str(row, "targetOrgUnitId"),
                    str(row, "targetOrgName"),
                    str(row, "status"),
                    effectDate,
                    str(row, "operatorName"),
                    str(row, "parentChangeId"),
                    bool(row, "materializedAt")));
        }
        return new ChangePage(items, total, safePage, safeSize);
    }

    private String deriveChangeNo(String changeId, String effectDate) {
        String tail = changeId.length() <= 6 ? changeId : changeId.substring(changeId.length() - 6);
        String date = effectDate == null ? "" : effectDate.replace("-", "");
        return "CHG-" + date + "-" + tail;
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v == null ? null : String.valueOf(v);
    }

    private static boolean bool(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toLowerCase());
        }
        return v != null;
    }

    public record ChangeRow(
            String changeId,
            String changeNo,
            String changeType,
            String targetOrgUnitId,
            String targetOrgName,
            String status,
            String effectDate,
            String operatorName,
            String parentChangeId,
            boolean materialized
    ) {
    }

    public record ChangePage(List<ChangeRow> items, int total, int page, int size) {
    }
}
