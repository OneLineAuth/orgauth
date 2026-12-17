package com.orgauth.common.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.time.ClockProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 审计日志写入（{@code orgauth_core.audit_log}，只追加不更新不删除）。
 *
 * <p><b>为什么放在 common 而不是各域自己写</b>：审计是横切关注点，三条硬要求必须全项目一致——
 * 字段含义一致、失败策略一致、脱敏策略一致。分散到 4 个模块各写一份，半年后一定不一样。</p>
 *
 * <p><b>为什么不用 {@code @Component}</b>：各服务的组件扫描起点是自己的包
 * （{@code com.orgauth.authz} 等），扫不到 common 下的类。
 * 由 {@code OrgAuthCommonAutoConfiguration} 显式注册，才能被所有服务拿到——
 * 这也是 common 里其它内核 bean（时钟、ID 生成器）的做法。</p>
 *
 * <p><b>失败的取舍（2026-11-06 修正）</b>：审计写入失败时<b>让业务一起失败</b>，不吞异常。</p>
 *
 * <p>最初的写法是 catch 掉异常并打 ERROR，理由是"业务优先"。这个理由是错的，两个层面都错：</p>
 * <ol>
 *   <li><b>技术上</b>：PostgreSQL 的 INSERT 失败后事务进入 aborted 状态，
 *       后续任何 SQL 都会报错——异常被吞了，业务照样会回滚。所谓"业务优先"并不成立，
 *       只是把失败原因藏起来，让排查变难。</li>
 *   <li><b>业务上</b>：如果改用独立事务（REQUIRES_NEW），审计不会拖垮业务，
 *       但会出现"业务回滚了、审计记录还在"——库里写着某部门已被撤销，而实际没撤。
 *       <b>审计说谎比没有审计更危险</b>，因为没人会去怀疑审计表。</li>
 * </ol>
 *
 * <p>正确做法是合规系统的通例：<b>没有留痕，就没有操作</b>。
 * 审计写不进去，说明存储或结构出了问题，此时继续落业务数据才是真正的风险。</p>
 */
public class AuditTrail {

    private static final Logger log = LoggerFactory.getLogger(AuditTrail.class);

    private final AuditLogMapper mapper;
    private final IdGenerator idGenerator;
    private final ClockProvider clock;
    private final ObjectMapper objectMapper;

    public AuditTrail(AuditLogMapper mapper, IdGenerator idGenerator, ClockProvider clock,
                      ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    /**
     * 记录一次业务变更。
     *
     * @param actionType 动作类型，用大写英文下划线，如 {@code ORG_UNIT_CREATE}、{@code ASSIGNMENT_END}
     * @param entityType 实体类型，如 {@code ORG_UNIT}、{@code ASSIGNMENT}、{@code ROLE}
     * @param entityId   实体 ID
     * @param before     变更前快照（可为 null；创建类操作为 null）
     * @param after      变更后快照（可为 null）
     * @param diff       关键字段差异（可为 null）
     */
    public void record(String actionType, String entityType, String entityId,
                       Map<String, Object> before, Map<String, Object> after,
                       Map<String, Object> diff) {
        recordAs(com.orgauth.common.temporal.ActorContext.current(),
                actionType, entityType, entityId, before, after, diff);
    }

    /**
     * 指定操作人写审计。
     *
     * <p>用于"操作人不是当前令牌主体，而是判定/请求里已解析出来的主体"的场景
     * （例如 ADR-015 穿透审计要求 {@code operator_id=party_id}）。其余字段与
     * {@link #record} 完全相同，失败策略也相同：不吞异常，与业务同事务回滚。</p>
     */
    public void recordAs(String operatorId, String actionType, String entityType, String entityId,
                         Map<String, Object> before, Map<String, Object> after,
                         Map<String, Object> diff) {
        String tenantId = TenantContext.require();
        Map<String, Object> safeDiff = diff == null ? Map.of() : diff;
        // after_snapshot 只存"业务上需要追溯"的字段，不存整行——
        // 整行会把时态列、审计列一起存进去，日志体积翻几倍且没有追溯价值
        try {
            mapper.insert(idGenerator.nextId(), tenantId, operatorId, actionType,
                    entityType, entityId,
                    objectMapper.writeValueAsString(safeDiff),
                    after == null ? null : objectMapper.writeValueAsString(after),
                    clock.now());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 序列化失败是程序员错误（传了不可序列化的对象），必须暴露
            throw new IllegalStateException(
                    "审计日志序列化失败 action=" + actionType + " entity=" + entityType + "/" + entityId, e);
        }
        // 注意：不做 catch(Exception) 兜底。数据库异常会让业务事务一起回滚，这是刻意的（见类注释）。
    }

    /** 便捷方法：只记动作与目标，不记快照（如"查询类敏感操作"）。 */
    public void record(String actionType, String entityType, String entityId) {
        record(actionType, entityType, entityId, null, null, null);
    }

    /** 构造差异对象的小工具：只放真正变化的字段。 */
    public static Map<String, Object> diff(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }
}
