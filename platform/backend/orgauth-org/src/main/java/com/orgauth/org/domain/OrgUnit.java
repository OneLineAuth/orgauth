package com.orgauth.org.domain;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.RecordStatus;
import com.orgauth.common.temporal.TemporalEntity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 组织单元（org_unit）领域实体 —— 这是"其他域照抄"的样板。
 *
 * <p><b>为什么继承 TemporalEntity 而不是复制一份时态字段：</b>
 * 时态四字段的语义（闭开区间、tx 轴系统专有、infinity 表示）必须全项目一致。
 * 让每个域自己写一遍，早晚有一张表把 valid_to 写成可空、或者把 9999-12-31 当哨兵，
 * 而这类错误在数据量小时根本测不出来。
 *
 * <p><b>为什么领域实体不依赖 contract 的 DTO：</b>
 * 规范 §2 规定 domain 只依赖 common。DTO → 实体的转换放在 app 层（Assembler），
 * 这样 domain 可以被纯 JUnit 测试覆盖（不启 Spring），也避免"改一个前端字段名导致 domain 编译失败"。
 *
 * <p><b>为什么"修改"返回新对象而不是 setter：</b>
 * 时态写入必须是"旧行闭合 + 新行插入"，如果允许对同一个对象 setOrgName 再 save，
 * 调用方会自然地写出原地更新的心智模型。用 {@link #newVersionWith} 返回副本，
 * 让"改"在 API 上就等于"产生新版本"，与内核语义同构。
 */
public class OrgUnit extends TemporalEntity {

    private String orgCode;
    private String orgName;
    private OrgUnitNature orgNature;
    private LifecycleStatus lifecycleStatus = LifecycleStatus.NORMAL;
    private String legalEntityId;

    /**
     * 父节点 ID —— <b>派生字段，不是 org_unit 的列</b>。
     *
     * <p>依据 platform/sql/V3__org.sql（DDL 单一来源，评审 F1）：org_unit 表没有 parent_id，
     * 父子关系在 {@code orgauth_org.org_hierarchy}（多视图、带 ltree path）。
     * 因此本字段不参与 insert、不入不可变列快照，只由查询侧 LATERAL 子查询或树构建逻辑填充。
     * 写层级关系是 org_hierarchy 的职责（TODO，见 README）。
     */
    private String parentId;

    /** JSONB 自定义字段；骨架阶段用原始 JSON 字符串承载，避免过早绑定 Jackson 类型处理。 */
    private String ext;

    /** MyBatis 实例化需要无参构造；业务代码请用 {@link #create}。 */
    public OrgUnit() {
    }

    public static OrgUnit create(String id, String orgCode, String orgName, OrgUnitNature orgNature,
                                 String legalEntityId, String parentId, String ext) {
        OrgUnit unit = new OrgUnit();
        unit.setId(id);
        unit.orgCode = orgCode;
        unit.orgName = orgName;
        unit.orgNature = orgNature;
        unit.legalEntityId = legalEntityId;
        unit.parentId = parentId;
        // ext 在库里是 NOT NULL（JSONB）：空对象表示"没有自定义字段"，
        // 不允许写 NULL。调用方传 null 一律归一成 {}，把"缺省"这件事收在领域层一处，
        // 而不是让每个 Repository / Mapper 各自 coalesce 一遍。
        unit.ext = normalizeExt(ext);
        unit.lifecycleStatus = LifecycleStatus.NORMAL;
        unit.assertInvariants();
        return unit;
    }

    /** 自定义字段归一：null / 空白 → {@code {}}，保持 JSONB 合法且非空。 */
    private static String normalizeExt(String ext) {
        return (ext == null || ext.isBlank()) ? "{}" : ext;
    }

    /**
     * 产生"新一版"的草稿：业务可变列改掉，其余（含 id / tenantId）保持不变。
     *
     * <p>注意这里**没有**动 validFrom / transactionFrom / versionNo ——
     * 那些由内核 {@code AbstractTemporalRepository} 在写入时统一重塑。
     * 如果这里也设置一次，会出现"两个地方定义新版本时态字段"，早晚不一致。
     */
    public OrgUnit newVersionWith(String newName, String newExt) {
        OrgUnit copy = copyBusinessFields();
        if (newName != null && !newName.isBlank()) {
            copy.orgName = newName;
        }
        if (newExt != null) {
            copy.ext = newExt;
        }
        copy.assertInvariants();
        return copy;
    }

    /**
     * 仅供变更工单执行器使用：改生命周期状态（system-only 列）。
     * 业务 PATCH 接口不暴露该能力，守卫会在运行期拒绝非系统 actor。
     */
    public OrgUnit withLifecycle(LifecycleStatus status) {
        OrgUnit copy = copyBusinessFields();
        copy.lifecycleStatus = status;
        return copy;
    }

    private OrgUnit copyBusinessFields() {
        OrgUnit copy = new OrgUnit();
        copy.setId(getId());
        copy.setTenantId(getTenantId());
        copy.setVersionNo(getVersionNo());
        copy.setCreatedBy(getCreatedBy());
        copy.orgCode = this.orgCode;
        copy.orgName = this.orgName;
        copy.orgNature = this.orgNature;
        copy.lifecycleStatus = this.lifecycleStatus;
        copy.legalEntityId = this.legalEntityId;
        copy.parentId = this.parentId;
        copy.ext = this.ext;
        return copy;
    }

    /**
     * 领域不变量（纯 Java，可在没有数据库的情况下单测）。
     *
     * <p>注意这里只放"实体自身必须成立"的规则；"父节点是否存在/是否成环"需要查库，
     * 属于领域服务 + 应用编排的职责（TODO）。
     */
    public void assertInvariants() {
        if (orgCode == null || orgCode.isBlank()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "org_code 不能为空");
        }
        if (orgNature == null) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT, "orgNature 不能为空");
        }
        // 冻结包 §4：虚拟域节点 legal_entity_id 必须为空
        if (orgNature.isVirtualOnly() && legalEntityId != null && !legalEntityId.isBlank()) {
            throw BizException.of(KernelErrorCode.INVALID_ARGUMENT,
                    "VIRTUAL 节点不允许挂法人主体：legalEntityId=" + legalEntityId);
        }
        // 已撤销的组织不允许再有新的业务版本
        if (lifecycleStatus != null && lifecycleStatus.isTerminated()
                && getRecordStatus() != RecordStatus.SUPERSEDED) {
            throw BizException.of(KernelErrorCode.SYSTEM_ONLY_COLUMN,
                    "组织已 DISSOLVED，不能再产生业务新版本");
        }
    }

    /**
     * 列快照：供不可变守卫逐列比对。
     *
     * <p>key 必须与 {@code orgauth.temporal.tables.org_unit.*} 配置中的列名完全一致，
     * 否则守卫会当作"该列未声明"而跳过（fail-open）。配套单测会断言
     * "配置里的每一列都出现在快照中"。
     */
    @Override
    public Map<String, Object> columnSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(super.columnSnapshot());
        snapshot.put("org_unit_id", getId());
        snapshot.put("org_code", orgCode);
        snapshot.put("org_name", orgName);
        snapshot.put("org_nature", orgNature == null ? null : orgNature.name());
        snapshot.put("lifecycle_status", lifecycleStatus == null ? null : lifecycleStatus.name());
        snapshot.put("legal_entity_id", legalEntityId);
        // parent_id 刻意不入快照：它不是 org_unit 的列（在 org_hierarchy 里）。
        // 放进来会让守卫把"层级迁移"误判为节点自身不可变列被改。
        snapshot.put("ext", ext);
        return snapshot;
    }

    public String getOrgCode() {
        return orgCode;
    }

    public void setOrgCode(String orgCode) {
        this.orgCode = orgCode;
    }

    public String getOrgName() {
        return orgName;
    }

    public void setOrgName(String orgName) {
        this.orgName = orgName;
    }

    public OrgUnitNature getOrgNature() {
        return orgNature;
    }

    public void setOrgNature(OrgUnitNature orgNature) {
        this.orgNature = orgNature;
    }

    public LifecycleStatus getLifecycleStatus() {
        return lifecycleStatus;
    }

    public void setLifecycleStatus(LifecycleStatus lifecycleStatus) {
        this.lifecycleStatus = lifecycleStatus;
    }

    public String getLegalEntityId() {
        return legalEntityId;
    }

    public void setLegalEntityId(String legalEntityId) {
        this.legalEntityId = legalEntityId;
    }

    public String getParentId() {
        return parentId;
    }

    public void setParentId(String parentId) {
        this.parentId = parentId;
    }

    public String getExt() {
        return ext;
    }

    public void setExt(String ext) {
        this.ext = ext;
    }
}
