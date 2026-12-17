package com.orgauth.common.temporal;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 时态实体基类：双时态四字段 + 版本号 + 状态 + 审计列。
 *
 * <p><b>两条时间轴必须分清楚（这是整个系统的地基）：</b>
 * <ul>
 *   <li><b>valid 轴</b>（valid_from / valid_to）：业务上"什么时候成立"。由人决定。</li>
 *   <li><b>tx 轴</b>（transaction_from / transaction_to）：系统"什么时候知道这件事"。由系统决定，人不可写。</li>
 * </ul>
 * 混用这两条轴是本类项目最典型的建模错误：把"6/1 生效的调岗在 6/15 才录入"直接写成 valid_from=6/15，
 * 历史报表就会显示"6/1-6/15 此人没有岗位"。正确做法是 valid_from=6/1、transaction_from=6/15，
 * 于是 as_known_at=6/10 查不到、as_known_at=6/20 查得到 —— 这就是冻结包 §8.3 的 A2 断言。
 *
 * <p><b>为什么 id 跨版本不变、行唯一性是 (id, version_no)：</b>
 * 每次变更都插入新行，若 id 每行新生成，就失去了"同一个业务实体"的标识，
 * as_of 查询与版本链都要靠 org_code 反查，而 org_code 复用/改码时会断链。
 * 因此 id = 业务实体 ID（org_unit_id），一行一个版本，主键 (org_unit_id, version_no)。
 * 冻结包 §2.1 的通用列 id 在时态表上按此理解，已在建表脚本注释中标注为评审点。
 *
 * <p><b>为什么 temporal 四字段在这里有默认值、且不提供业务 setter：</b>
 * 时态字段是系统专有列（规范 §8.1：时态字段不出现在 API 入参）。
 * 这里保留 public setter 仅为 MyBatis 映射需要，写入路径一律由
 * {@link AbstractTemporalRepository} 重塑这四个字段，调用方传什么都无效。
 */
public abstract class TemporalEntity {

    /** 业务实体 ID（雪花字符串），跨版本不变；行唯一性 = (id, versionNo)。 */
    private String id;

    /** 租户，永不可变。SQL 的租户条件由基础设施层从 TenantContext 注入，不依赖此处字段。 */
    private String tenantId;

    /* ---------------- valid 轴：业务时间 ---------------- */
    private Instant validFrom;
    private Instant validTo = TemporalConstants.INFINITY;

    /* ---------------- tx 轴：系统时间（人不可写） ---------------- */
    private Instant transactionFrom;
    private Instant transactionTo = TemporalConstants.INFINITY;

    private RecordStatus recordStatus = RecordStatus.PLANNED;

    /** 该实体的第几个版本，从 1 递增；对外事件的 entity_version 与 SDK 缓存键都用它。 */
    private int versionNo = 1;

    private String createdBy;
    private Instant createdAt;
    private String updatedBy;
    private Instant updatedAt;

    /** 该行在"当前认识"下是否为热行。 */
    public boolean isHot() {
        return TemporalConstants.isInfinity(transactionTo);
    }

    /** 闭开区间：valid_from <= t < valid_to。 */
    public boolean isValidAt(Instant t) {
        Objects.requireNonNull(t, "t 不能为空");
        return !validFrom.isAfter(t) && validTo.isAfter(t);
    }

    /** 闭开区间：transaction_from <= t < transaction_to。 */
    public boolean isKnownAt(Instant t) {
        Objects.requireNonNull(t, "t 不能为空");
        return !transactionFrom.isAfter(t) && transactionTo.isAfter(t);
    }

    /**
     * 闭合旧行：**只能由系统调用**。
     *
     * <p>这是全项目唯一允许的"UPDATE 已有行"的语义 —— 且只改 tx 轴与状态，不碰任何业务字段。
     * valid 轴是否同时切分由 {@link #splitValidTime(Instant)} 单独决定，
     * 因为"业务时间切分"和"认识时间纠正"是两件事（见 AbstractTemporalRepository#closeAndInsert 注释）。
     */
    public void supersede(Instant transactionNow) {
        Objects.requireNonNull(transactionNow, "transactionNow 不能为空");
        if (!isHot()) {
            throw new IllegalStateException("该行已被闭合，不能重复闭合：id=" + id + ", version=" + versionNo);
        }
        this.transactionTo = transactionNow;
        this.recordStatus = RecordStatus.SUPERSEDED;
        this.updatedAt = transactionNow;
    }

    /** 切分 valid 轴（业务上"从某时点起旧版本不再成立"）。只允许向前切，否则会产生空区间。 */
    public void splitValidTime(Instant validTo) {
        Objects.requireNonNull(validTo, "validTo 不能为空");
        if (!validTo.isAfter(this.validFrom)) {
            throw new IllegalArgumentException(
                    "valid_to 必须晚于 valid_from：from=" + validFrom + ", to=" + validTo);
        }
        this.validTo = validTo;
    }

    /**
     * 把本对象（承载"新一版的业务字段"）塑造成合法的新版本行。
     * 时态字段在这里被系统强制覆盖，忽略调用方传入的任何值。
     */
    public void stampAsNewVersion(Instant effectiveFrom, Instant transactionNow, RecordStatus status) {
        Objects.requireNonNull(effectiveFrom, "effectiveFrom 不能为空");
        Objects.requireNonNull(transactionNow, "transactionNow 不能为空");
        this.validFrom = effectiveFrom;
        this.validTo = TemporalConstants.INFINITY;
        this.transactionFrom = transactionNow;
        this.transactionTo = TemporalConstants.INFINITY;
        this.recordStatus = status;
        this.createdAt = transactionNow;
        this.updatedAt = transactionNow;
    }

    /**
     * 列快照：列名 → 值，供 {@link TemporalWriteGuard} 做"不可变列"比对。
     *
     * <p>为什么用 Map 而不是反射读字段：反射拿不到列名（orgCode vs org_code）的映射，
     * 而不可变列的配置来自 DDL 冻结包的列名。让实体自己声明"我这一行对应的列值"，
     * 守卫就能与配置逐列对齐；且编译器会盯着这里的每个 key，改名时不会静默失配。
     *
     * <p>子类必须补上域内列（如 org_code），否则该列不会被校验 —— 这是 fail-open 的风险点，
     * 因此配套的单测会断言"配置里的不可变列必须出现在快照中"。
     */
    public Map<String, Object> columnSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("tenant_id", tenantId);
        snapshot.put("version_no", versionNo);
        snapshot.put("record_status", recordStatus);
        snapshot.put("valid_from", validFrom);
        snapshot.put("valid_to", validTo);
        snapshot.put("transaction_from", transactionFrom);
        snapshot.put("transaction_to", transactionTo);
        return snapshot;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getTenantId() {
        return tenantId;
    }

    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    public Instant getValidFrom() {
        return validFrom;
    }

    public void setValidFrom(Instant validFrom) {
        this.validFrom = validFrom;
    }

    public Instant getValidTo() {
        return validTo;
    }

    public void setValidTo(Instant validTo) {
        this.validTo = validTo;
    }

    public Instant getTransactionFrom() {
        return transactionFrom;
    }

    public void setTransactionFrom(Instant transactionFrom) {
        this.transactionFrom = transactionFrom;
    }

    public Instant getTransactionTo() {
        return transactionTo;
    }

    public void setTransactionTo(Instant transactionTo) {
        this.transactionTo = transactionTo;
    }

    public RecordStatus getRecordStatus() {
        return recordStatus;
    }

    public void setRecordStatus(RecordStatus recordStatus) {
        this.recordStatus = recordStatus;
    }

    public int getVersionNo() {
        return versionNo;
    }

    public void setVersionNo(int versionNo) {
        this.versionNo = versionNo;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
