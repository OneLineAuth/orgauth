package com.orgauth.authz.app;

import com.orgauth.contract.org.OrgUnitNameRow;
import com.orgauth.common.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 给集合展开结果补 {@code org_unit_name}（纯展示，不参与判定）。
 *
 * <p><b>两条硬约束：</b></p>
 * <ol>
 *   <li><b>不跨 schema 直读</b>：名称通过既有内部接口（{@code /internal/v1/org-units/names}，
 *       HMAC 通道）向 org 取，不在 authz 的 SQL 里出现 {@code orgauth_org.}。</li>
 *   <li><b>失败只降级、不报错</b>：拿不到名称时 {@code members} 置 null（前端回落显示编码），
 *       展开接口本身仍然成功——"显示不出中文名"不能让一次判定查询失败。</li>
 * </ol>
 */
@Service
public class CollectionMemberNameService {

    private static final Logger log = LoggerFactory.getLogger(CollectionMemberNameService.class);

    private final InternalSnapshotClient client;

    public CollectionMemberNameService(InternalSnapshotClient client) {
        this.client = client;
    }

    /**
     * 批量取组织名称（id → name），供角色分配列表等纯展示场景复用。
     *
     * <p>失败时返回空 Map，由调用方回落显示 id；展示信息缺失不能拖垮管理接口。</p>
     */
    public Map<String, String> namesById(List<String> orgUnitIds) {
        if (orgUnitIds == null || orgUnitIds.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, String> nameById = new LinkedHashMap<>();
            for (OrgUnitNameRow row : client.fetchOrgUnitNames(TenantContext.require(), orgUnitIds)) {
                if (row.orgUnitId() != null && row.orgName() != null) {
                    nameById.put(row.orgUnitId(), row.orgName());
                }
            }
            return nameById;
        } catch (RuntimeException e) {
            log.warn("组织名称批量补齐失败（已降级为只显示 id）：ids={} err={}",
                    orgUnitIds.size(), e.getMessage());
            return Map.of();
        }
    }

    /**
     * 给展开结果补名称。id 列表为空时直接返回原对象（不发起内部调用）。
     */
    public CollectionDtos.MemberPage attachNames(CollectionDtos.MemberPage page) {
        if (page == null) return null;
        List<String> ids = page.orgUnitIds();
        if (ids == null || ids.isEmpty()) {
            return page.withMembers(List.of());
        }
        try {
            List<OrgUnitNameRow> rows = client.fetchOrgUnitNames(TenantContext.require(), ids);
            Map<String, String> nameById = new LinkedHashMap<>();
            for (OrgUnitNameRow row : rows) {
                if (row.orgUnitId() != null && row.orgName() != null) {
                    nameById.put(row.orgUnitId(), row.orgName());
                }
            }
            List<CollectionDtos.MemberItem> items = new ArrayList<>(ids.size());
            for (String id : ids) {
                items.add(new CollectionDtos.MemberItem(id, nameById.get(id)));
            }
            return page.withMembers(List.copyOf(items));
        } catch (RuntimeException e) {
            // 名称只是展示信息：内部接口不可用 / 未配置 token 时保持 null，控制台回落显示编码
            log.warn("集合成员名称补齐失败（已降级为只返回 id）：collection={} ids={} err={}",
                    page.collectionId(), ids.size(), e.getMessage());
            return page;
        }
    }
}
