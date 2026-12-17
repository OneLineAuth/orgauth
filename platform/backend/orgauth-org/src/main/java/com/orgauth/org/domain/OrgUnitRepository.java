package com.orgauth.org.domain;

import com.orgauth.common.temporal.TemporalRepository;

import java.util.List;

/**
 * 组织仓储（domain 层的出站端口）。
 *
 * <p>为什么在 domain 定义接口、在 infra 实现：
 * app 层只依赖这个接口（规范 §2：app 只能通过接口用 infra），
 * 于是"换 ORM / 加缓存 / 打桩单测"都不需要改业务代码。
 *
 * <p>为什么继承 {@link TemporalRepository} 而不是自己再声明四个方法：
 * 时态语义必须全项目一致。继承后，任何"想给 org 加一个 update 方法"的念头
 * 都会立刻暴露为"给内核加方法"，从而在评审时被拦下。
 *
 * <p>租户条件不出现：仓储实现从 TenantContext 取，配合 RLS。
 */
public interface OrgUnitRepository extends TemporalRepository<OrgUnit> {

    /** 编码全局唯一且永不复用（冻结包 U01：包含已撤销组织，因此不能只查热行）。 */
    boolean existsByCode(String orgCode);

    /**
     * 按编码取当前热行（用于 409 冲突体里回带 existing_org_name）。
     * 编码只被历史行占用时返回 {@code Optional.empty()}，调用方按"无既有名称"处理。
     */
    java.util.Optional<OrgUnit> findCurrentByCode(String orgCode);

    /**
     * 取该编码"历史上最后一版"的组织名称（含已撤销），用于 {@code TS-ORG-1005} 的
     * {@code occupied_by_org_name}。
     *
     * <p>为什么单独一个方法而不是复用 findCurrentByCode：编码被历史占用时当前行根本不存在，
     * 只有历史行；而 1005 的文案必须告诉 HR"这个编码曾属于谁"，否则用户只会看到"不可用"却不知原因。
     */
    String findLatestOrgNameByCode(String orgCode);

    /** 直接下级（当前态）；用于树渲染与"有下级不能撤销"的校验。 */
    List<OrgUnit> findChildren(String parentId);

    /**
     * 该部门当前在职人数（撤销前校验 {@code TS-ORG-1002} 用）。
     *
     * <p>放在仓储端口而不是 app 直接查 assign schema：app 只表达"这个部门还有没有人"，
     * 不关心人存在哪张表。实现方走只读查询，不写 assign（ADR-005 禁止跨 schema 写）。</p>
     */
    int countActiveAssignments(String orgUnitId);
}
