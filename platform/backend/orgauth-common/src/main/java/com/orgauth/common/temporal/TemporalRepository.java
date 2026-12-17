package com.orgauth.common.temporal;

import java.time.Instant;
import java.util.Optional;

/**
 * 双时态仓储接口：**唯一**的时态读写入口。
 *
 * <p><b>为什么是接口 + 抽象模板，而不是直接给一个 MyBatis Mapper：</b>
 * 时态写入的"顺序"（读热行 → 校验不可变列 → CAS 闭合旧行 → 插入新行）比"SQL 怎么写"更重要。
 * 把顺序沉到 {@link AbstractTemporalRepository}，各域只需要回答四个问题：
 * 怎么读一行、怎么闭一行、怎么插一行、表叫什么。
 * 好处有三：
 * <ol>
 *   <li>换 ORM（MyBatis → jOOQ / JPA）时，只需再写一个 AbstractTemporalRepository 子类，
 *       业务代码与 {@code TemporalRepository} 的调用点零改动；</li>
 *   <li>并发闭合的 CAS 语义只有一处实现，不会出现"org 域校验了、assign 域忘了"；</li>
 *   <li>本接口出现在 domain 层（不依赖 Spring / MyBatis），domain 的单元测试可以用内存实现替换。</li>
 * </ol>
 *
 * <p><b>为什么没有 update 方法，也没有 delete：</b>
 * 规范 §10 与冻结包 §3 铁律 1：业务"修改"只能产生新版本行，旧行只允许系统改 transaction_to。
 * 接口层面不提供 update，是为了让"原地改"在编译期就写不出来 —— 这比在 Review 里靠人眼找 UPDATE 可靠得多。
 * 终止语义（撤销/离职）用 {@link #close}，也不是物理删除（CI 门禁 G6 会扫描 DELETE）。
 *
 * <p>租户参数刻意不出现：租户永远来自 {@link com.orgauth.common.tenant.TenantContext}，
 * 由基础设施层注入 SQL，配合 PG RLS 形成双层防线。若把 tenantId 做成参数，
 * 就必然有人传错或传 null，而 null 在 SQL 里不会报错，只会静默查全租户。
 */
public interface TemporalRepository<T extends TemporalEntity> {

    /** 当前态：现在生效且未被闭合的那一行。 */
    Optional<T> findCurrent(String entityId);

    /**
     * 业务时点 / 审计举证。
     *
     * @param asOf      业务时点，null 表示当前
     * @param asKnownAt 认识时点，null 表示"按最新认知"（等价 transaction_to = 'infinity'）
     */
    Optional<T> findAsOf(String entityId, Instant asOf, Instant asKnownAt);

    /**
     * 新建（version_no = 1）。这是唯一的新建入口。
     *
     * @param effectiveFrom 业务生效时点；晚于当前时间则落为 PLANNED，由翻转 Job 推送为 ACTIVE
     */
    T insert(T entity, Instant effectiveFrom);

    /**
     * 修改的唯一姿势：闭合当前热行 + 插入新版本行，同一事务。
     *
     * @param entity        承载"新一版业务字段"的对象（时态字段会被内核强制重塑，传什么都无效）
     * @param effectiveFrom 业务生效时点
     * @return 已落库的新版本行（含 version_no / transaction_from / record_status）
     */
    T closeAndInsert(T entity, Instant effectiveFrom);

    /**
     * 终止：只闭合，不产生后继版本（撤销、离职、关系解除）。
     *
     * @param entity        待终止实体（只取其 id；状态以数据库当前热行为准）
     * @param effectiveFrom 业务终止时点
     */
    void close(T entity, Instant effectiveFrom);
}
