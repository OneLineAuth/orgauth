package com.orgauth.org.app;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.org.infra.ChangePreviewMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 变更影响预览（B3 §4 / 契约 §4 的五段结构）。
 *
 * <p><b>只读、幂等、可反复调用</b>：预览不落库，HR 可以反复刷。只有"提交"才落
 * {@code org_change_impact_item}（那条链路在提交接口里）。
 *
 * <p><b>当前五种变更类型都有预览</b>：DISSOLVE / MERGE / SPLIT / MOVE / LEVEL_CHANGE。
 * 预览不落库，执行前会以"当下的组织事实"重新调用一次（见 ChangeExecuteService），
 * 因为用户从点预览到点执行之间，别人可能刚往这个部门调了人、加了子部门。</p>
 */
@Service
public class ChangePreviewService {

    private final ChangePreviewMapper mapper;

    public ChangePreviewService(ChangePreviewMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public ChangeDtos.PreviewResult preview(ChangeDtos.PreviewRequest request) {
        String tenantId = TenantContext.require();
        if (request == null || request.changeType() == null) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "change_type 不能为空");
        }
        if (request.targetOrgUnitId() == null || request.targetOrgUnitId().isBlank()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT, "target_org_unit_id 不能为空");
        }
        if (!"DISSOLVE".equals(request.changeType()) && !"MERGE".equals(request.changeType())
                && !"SPLIT".equals(request.changeType()) && !"MOVE".equals(request.changeType())
                && !"LEVEL_CHANGE".equals(request.changeType())) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "预览暂支持 DISSOLVE / MERGE / SPLIT / MOVE / LEVEL_CHANGE");
        }

        if ("MERGE".equals(request.changeType())) {
            return previewMerge(tenantId, request);
        }
        if ("SPLIT".equals(request.changeType())) {
            return previewSplit(tenantId, request);
        }
        if ("MOVE".equals(request.changeType())) {
            return previewMove(tenantId, request, false);
        }
        if ("LEVEL_CHANGE".equals(request.changeType())) {
            return previewMove(tenantId, request, true);
        }

        Map<String, Object> org = mapper.selectOrgUnit(tenantId, request.targetOrgUnitId());
        if (org == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "组织不存在或当前无有效行：" + request.targetOrgUnitId());
        }
        String orgName = str(org, "orgName");
        String lifecycle = str(org, "lifecycleStatus");

        int activeAssignments = mapper.countActiveAssignments(tenantId, request.targetOrgUnitId());
        int children = mapper.countChildren(tenantId, request.targetOrgUnitId());
        int activeChanges = mapper.countActiveChanges(tenantId, request.targetOrgUnitId(),
                request.excludeChangeId());
        int targetedPolicies = mapper.countTargetedScopePolicies(tenantId, request.targetOrgUnitId());
        int rolesLost = mapper.countRolesOnOrgPeople(tenantId, request.targetOrgUnitId());

        List<ChangeDtos.Issue> blockings = new ArrayList<>();
        List<ChangeDtos.Issue> warnings = new ArrayList<>();
        List<ChangeDtos.Issue> infos = new ArrayList<>();

        // R01：目标已撤销
        if ("DISSOLVED".equals(lifecycle)) {
            blockings.add(new ChangeDtos.Issue("R01", "BLOCK",
                    "目标部门已撤销，不能作为变更对象", "选择其他有效部门", false));
        }
        // R02：目标冻结
        if ("FROZEN".equals(lifecycle)) {
            blockings.add(new ChangeDtos.Issue("R02", "BLOCK",
                    "目标部门处于冻结状态（处理纠纷中）", "先解冻再发起变更", false));
        }
        // R03：仍有在职人员 —— 这是 B3 里最常触发的一条
        if (activeAssignments > 0) {
            blockings.add(new ChangeDtos.Issue("R03", "BLOCK",
                    "该部门仍有 " + activeAssignments + " 人在职，只能冻结、不能撤销",
                    "先把人员迁到目标部门，或改为「冻结」", false));
        }
        // R04：仍有子部门
        if (children > 0) {
            blockings.add(new ChangeDtos.Issue("R04", "BLOCK",
                    "该部门仍有 " + children + " 个直接下级部门",
                    "先迁移或撤销子部门", false));
        }
        // R05：已有进行中的变更（数据库 X03 互斥索引也会拦）
        if (activeChanges > 0) {
            blockings.add(new ChangeDtos.Issue("R05", "BLOCK",
                    "该部门已有 " + activeChanges + " 个进行中的变更",
                    "先处理上一个变更（待确认或执行中）", false));
        }
        // R08：范围策略指向该节点
        if (targetedPolicies > 0) {
            blockings.add(new ChangeDtos.Issue("R08", "BLOCK",
                    "有 " + targetedPolicies + " 条数据范围策略指向该部门",
                    "先把这些策略重新指定到有效节点，否则会留下幽灵权限", false));
        }
        // R12：影响面过大时建议分批（这里只对"人多"给警告）
        if (activeAssignments > 200) {
            warnings.add(new ChangeDtos.Issue("R12", "WARN",
                    "一次变更影响 " + activeAssignments + " 人，建议拆成多批执行", "分批提交", false));
        }
        // R13：矩阵/虚线汇报需要人工重排（B3 §3.2）
        infos.add(new ChangeDtos.Issue("R13", "INFO",
                "条线（虚线/矩阵）汇报不会自动重排，变更后需人工确认", null, false));

        List<ChangeDtos.ImpactItem> items = new ArrayList<>();
        for (Map<String, Object> row : mapper.selectActiveAssignments(tenantId, request.targetOrgUnitId())) {
            boolean primary = bool(row, "primary");
            items.add(new ChangeDtos.ImpactItem(
                    "ASG-" + str(row, "assignmentId"),
                    "ASSIGNMENT",
                    str(row, "assignmentId"),
                    str(row, "partyName") + "（" + str(row, "partyId") + "）",
                    primary ? "CLOSE" : "CLOSE",
                    false,                       // 有阻断项时默认不勾选，避免 HR 误提交
                    "BLOCK",
                    "该人员任职于将被撤销的部门：" + orgName,
                    Map.of("org_name", orgName, "is_primary", primary)));
        }

        int estimatedMs = 200 + activeAssignments * 15 + children * 20;
        ChangeDtos.Summary summary = new ChangeDtos.Summary(
                activeAssignments, rolesLost, 0, targetedPolicies, blockings.size(), estimatedMs);

        return new ChangeDtos.PreviewResult(blockings, warnings, infos, summary, items);
    }

    /**
     * MERGE（合并）预览：把 sources[] 并入 target。
     *
     * <p><b>关键语义：人员是"迁移"而不是"重建"</b> —— 迁移走任职的 closeAndInsert，
     * <b>任职 ID 不变</b>，因此挂在任职上的角色自动跟着走（rolesLost = 0）。
     * 如果实现成"关旧任职 + 建新任职"，任职 ID 会变，所有人的角色都会掉，
     * 而预览里若还显示 rolesLost=0，那就是在骗人。</p>
     */
    private ChangeDtos.PreviewResult previewMerge(String tenantId, ChangeDtos.PreviewRequest request) {
        String targetId = request.targetOrgUnitId();
        List<String> sourceIds = new ArrayList<>();
        if (request.sources() != null) {
            for (ChangeDtos.SourceInput source : request.sources()) {
                if (source != null && source.orgUnitId() != null && !source.orgUnitId().isBlank()
                        && !sourceIds.contains(source.orgUnitId())) {
                    sourceIds.add(source.orgUnitId());
                }
            }
        }
        if (sourceIds.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "MERGE 至少要指定一个源部门（sources 不能为空）");
        }
        if (sourceIds.contains(targetId)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "载体部门（target）不能同时作为源部门：" + targetId);
        }

        Map<String, Object> target = mapper.selectOrgUnit(tenantId, targetId);
        if (target == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "载体部门不存在或当前无有效行：" + targetId);
        }
        String targetName = str(target, "orgName");
        List<ChangeDtos.Issue> blockings = new ArrayList<>();
        List<ChangeDtos.Issue> warnings = new ArrayList<>();
        List<ChangeDtos.Issue> infos = new ArrayList<>();

        String targetLifecycle = str(target, "lifecycleStatus");
        if ("DISSOLVED".equals(targetLifecycle)) {
            blockings.add(new ChangeDtos.Issue("R01", "BLOCK",
                    "载体部门已撤销，不能作为合并目标", "选择一个有效部门作为载体", false));
        }
        if ("FROZEN".equals(targetLifecycle)) {
            blockings.add(new ChangeDtos.Issue("R02", "BLOCK",
                    "载体部门处于冻结状态", "先解冻再发起合并", false));
        }
        if (mapper.countActiveChanges(tenantId, targetId, request.excludeChangeId()) > 0) {
            blockings.add(new ChangeDtos.Issue("R05", "BLOCK",
                    "载体部门已有进行中的变更", "先处理上一个变更", false));
        }

        int totalPeople = 0;
        int totalPolicies = 0;
        List<ChangeDtos.ImpactItem> items = new ArrayList<>();

        for (String sourceId : sourceIds) {
            Map<String, Object> source = mapper.selectOrgUnit(tenantId, sourceId);
            if (source == null) {
                blockings.add(new ChangeDtos.Issue("R07", "BLOCK",
                        "源部门不存在或当前无有效行：" + sourceId, "刷新组织树后重新选择源部门", false));
                continue;
            }
            String sourceName = str(source, "orgName");
            if ("DISSOLVED".equals(str(source, "lifecycleStatus"))) {
                blockings.add(new ChangeDtos.Issue("R07", "BLOCK",
                        "源部门「" + sourceName + "」已撤销，不能参与合并", "从源部门中移除它", false));
                continue;
            }
            if (mapper.countActiveChanges(tenantId, sourceId, request.excludeChangeId()) > 0) {
                blockings.add(new ChangeDtos.Issue("R05", "BLOCK",
                        "源部门「" + sourceName + "」已有进行中的变更", "先处理该变更", false));
            }

            int policies = mapper.countTargetedScopePolicies(tenantId, sourceId);
            totalPolicies += policies;
            if (policies > 0) {
                blockings.add(new ChangeDtos.Issue("R08", "BLOCK",
                        "有 " + policies + " 条数据范围策略指向源部门「" + sourceName + "」",
                        "先把这些策略重新指定到载体部门，否则合并后会留下幽灵权限", false));
            }

            int children = mapper.countChildren(tenantId, sourceId);
            if (children > 0) {
                infos.add(new ChangeDtos.Issue("R11", "INFO",
                        "源部门「" + sourceName + "」的 " + children + " 个下级部门将改挂到「" + targetName + "」",
                        null, false));
            }

            for (Map<String, Object> row : mapper.selectActiveAssignments(tenantId, sourceId)) {
                totalPeople++;
                items.add(new ChangeDtos.ImpactItem(
                        "ASG-" + str(row, "assignmentId"),
                        "ASSIGNMENT",
                        str(row, "assignmentId"),
                        str(row, "partyName") + "（" + str(row, "partyId") + "）",
                        "MIGRATE",
                        true,
                        "INFO",
                        "从「" + sourceName + "」迁入「" + targetName + "」，任职 ID 不变、角色保留",
                        Map.of("org_name", targetName, "from_org", sourceName)));
            }
        }

        if (totalPeople > 200) {
            warnings.add(new ChangeDtos.Issue("R12", "WARN",
                    "一次合并迁移 " + totalPeople + " 人，建议按部门分批执行", "分批提交", false));
        }
        infos.add(new ChangeDtos.Issue("R13", "INFO",
                "条线（虚线/矩阵）汇报不会自动重排，合并后需人工确认", null, false));

        long estimatedMs = 300L + totalPeople * 20L + sourceIds.size() * 50L;
        ChangeDtos.Summary summary = new ChangeDtos.Summary(
                totalPeople, 0, 0, totalPolicies, blockings.size(), estimatedMs);
        return new ChangeDtos.PreviewResult(blockings, warnings, infos, summary, items);
    }

    /**
     * SPLIT（拆分）预览：把一个部门的人员/职责分流到若干目标部门。
     *
     * <p><b>V1 的三条明确假设</b>（业务方需确认，未确认前不应放开执行）：</p>
     * <ol>
     *   <li><b>拆分出的部门必须已存在</b>。OrgAuth的变更引擎不负责创建组织——
     *       组织创建走独立的 {@code POST /org-units}，两者职责分离。
     *       因此 {@code target_org_unit_id} 是<b>被拆的原部门</b>，{@code sources[]} 是<b>拆分目标</b>。</li>
     *   <li><b>人员默认留在原部门</b>。{@code member_plan} 未指定某人去向时按"保留"处理，
     *       并给出 WARN 提示——<b>不能默认把人搬走</b>，那是破坏性的猜测。</li>
     *   <li><b>角色随人不随部门</b>。迁移只改任职的 org_unit_id（保 ID），角色不变，
     *       因此 {@code roles_lost} 恒为 0；但分流到新部门后<b>数据范围会变</b>，这一点必须让 HR 知道。</li>
     * </ol>
     */
    private ChangeDtos.PreviewResult previewSplit(String tenantId, ChangeDtos.PreviewRequest request) {
        String sourceOrgId = request.targetOrgUnitId();
        List<String> targetIds = new ArrayList<>();
        if (request.sources() != null) {
            for (ChangeDtos.SourceInput source : request.sources()) {
                if (source != null && source.orgUnitId() != null && !source.orgUnitId().isBlank()
                        && !targetIds.contains(source.orgUnitId())) {
                    targetIds.add(source.orgUnitId());
                }
            }
        }
        if (targetIds.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "SPLIT 至少要指定一个拆分目标部门（sources 不能为空）");
        }
        if (targetIds.contains(sourceOrgId)) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "被拆部门不能同时作为拆分目标：" + sourceOrgId);
        }

        Map<String, Object> source = mapper.selectOrgUnit(tenantId, sourceOrgId);
        if (source == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "被拆部门不存在或当前无有效行：" + sourceOrgId);
        }
        String sourceName = str(source, "orgName");
        List<ChangeDtos.Issue> blockings = new ArrayList<>();
        List<ChangeDtos.Issue> warnings = new ArrayList<>();
        List<ChangeDtos.Issue> infos = new ArrayList<>();

        String lifecycle = str(source, "lifecycleStatus");
        if ("DISSOLVED".equals(lifecycle)) {
            blockings.add(new ChangeDtos.Issue("R01", "BLOCK",
                    "被拆部门已撤销，不能作为拆分源", "选择有效部门", false));
        }
        if (mapper.countActiveChanges(tenantId, sourceOrgId, request.excludeChangeId()) > 0) {
            blockings.add(new ChangeDtos.Issue("R05", "BLOCK",
                    "被拆部门已有进行中的变更", "先处理该变更", false));
        }

        int policies = mapper.countTargetedScopePolicies(tenantId, sourceOrgId);
        if (policies > 0) {
            blockings.add(new ChangeDtos.Issue("R08", "BLOCK",
                    "有 " + policies + " 条数据范围策略指向被拆部门「" + sourceName + "」",
                    "先把策略重新指定到拆分目标，否则分流后会出现幽灵权限", false));
        }

        for (String targetId : targetIds) {
            Map<String, Object> target = mapper.selectOrgUnit(tenantId, targetId);
            if (target == null) {
                blockings.add(new ChangeDtos.Issue("R07", "BLOCK",
                        "拆分目标部门不存在：" + targetId, "先创建目标部门再发起拆分", false));
                continue;
            }
            if ("DISSOLVED".equals(str(target, "lifecycleStatus"))) {
                blockings.add(new ChangeDtos.Issue("R07", "BLOCK",
                        "拆分目标「" + str(target, "orgName") + "」已撤销", "更换目标部门", false));
            }
        }

        // 人员：默认全部保留，未被 member_plan 指派的给 WARN
        int people = mapper.countActiveAssignments(tenantId, sourceOrgId);
        if (people > 0) {
            warnings.add(new ChangeDtos.Issue("R12", "WARN",
                    "被拆部门有 " + people + " 人。未在人员分流方案中指定去向的人，将全部保留在「"
                            + sourceName + "」", "在向导第二步补充人员去向", false));
        }
        infos.add(new ChangeDtos.Issue("R14", "INFO",
                "人员分流后角色不变（任职 ID 保留），但其数据范围会随新部门变化——"
                        + "请确认分流后这些人仍能看到该看的数据", null, false));
        infos.add(new ChangeDtos.Issue("R13", "INFO",
                "条线（虚线/矩阵）汇报不会自动重排，需人工确认", null, false));

        List<ChangeDtos.ImpactItem> items = new ArrayList<>();
        for (Map<String, Object> row : mapper.selectActiveAssignments(tenantId, sourceOrgId)) {
            items.add(new ChangeDtos.ImpactItem(
                    "ASG-" + str(row, "assignmentId"),
                    "ASSIGNMENT",
                    str(row, "assignmentId"),
                    str(row, "partyName") + "（" + str(row, "partyId") + "）",
                    "KEEP",
                    true,
                    "INFO",
                    "默认保留在「" + sourceName + "」，可在人员分流方案中改派到拆分目标",
                    Map.of("org_name", sourceName)));
        }

        long estimatedMs = 300L + people * 20L + targetIds.size() * 50L;
        ChangeDtos.Summary summary = new ChangeDtos.Summary(
                people, 0, 0, policies, blockings.size(), estimatedMs);
        return new ChangeDtos.PreviewResult(blockings, warnings, infos, summary, items);
    }

    /**
     * MOVE（搬迁）预览：把一棵子树挂到新的父节点下。
     *
     * <p><b>MOVE 的技术风险最高</b>：不是改一行数据，而是要把<b>整棵子树</b>的 ltree path
     * 与 depth 全部重算。中途失败就是脏树（部分节点指向旧 path、部分指向新 path），
     * 而脏树不会报错，只会让"某部门的下级"查询结果开始变得莫名其妙。</p>
     *
     * <p><b>MOVE 与 LEVEL_CHANGE 共用本方法</b>：两者执行时都走
     * {@code MoveExecutionService} 的整棵子树重写。差异只在规则层——
     * LEVEL_CHANGE 额外要求"一次只升/降一级"（R17），MOVE 允许跨级。
     * 这样"重写 + 校验"只写一次，不会出现两套逻辑各自走偏。</p>
     */
    private ChangeDtos.PreviewResult previewMove(String tenantId, ChangeDtos.PreviewRequest request,
                                                 boolean oneLevelOnly) {
        String movedId = request.targetOrgUnitId();
        List<String> newParentIds = new ArrayList<>();
        if (request.sources() != null) {
            for (ChangeDtos.SourceInput source : request.sources()) {
                if (source != null && source.orgUnitId() != null && !source.orgUnitId().isBlank()) {
                    newParentIds.add(source.orgUnitId());
                }
            }
        }
        if (newParentIds.isEmpty()) {
            throw new BizException(KernelErrorCode.INVALID_ARGUMENT,
                    "MOVE 必须指定新的父部门（sources[0]）");
        }
        String newParentId = newParentIds.get(0);

        Map<String, Object> moved = mapper.selectOrgUnit(tenantId, movedId);
        if (moved == null) {
            throw new BizException(KernelErrorCode.RESOURCE_NOT_FOUND,
                    "被搬迁部门不存在或当前无有效行：" + movedId);
        }
        String movedName = str(moved, "orgName");
        List<ChangeDtos.Issue> blockings = new ArrayList<>();
        List<ChangeDtos.Issue> warnings = new ArrayList<>();
        List<ChangeDtos.Issue> infos = new ArrayList<>();

        if (!"NORMAL".equals(str(moved, "lifecycleStatus"))) {
            blockings.add(new ChangeDtos.Issue("R02", "BLOCK",
                    "被搬迁部门当前为 " + str(moved, "lifecycleStatus") + "，只有 NORMAL 可以搬迁",
                    "先恢复或解冻该部门", false));
        }
        if (mapper.countActiveChanges(tenantId, movedId, request.excludeChangeId()) > 0) {
            blockings.add(new ChangeDtos.Issue("R05", "BLOCK",
                    "被搬迁部门已有进行中的变更", "先处理该变更", false));
        }

        Map<String, Object> newParent = mapper.selectOrgUnit(tenantId, newParentId);
        if (newParent == null) {
            blockings.add(new ChangeDtos.Issue("R07", "BLOCK",
                    "新父部门不存在：" + newParentId, "选择一个有效部门作为新父节点", false));
        } else if (!"NORMAL".equals(str(newParent, "lifecycleStatus"))) {
            blockings.add(new ChangeDtos.Issue("R02", "BLOCK",
                    "新父部门当前为 " + str(newParent, "lifecycleStatus") + "，不能挂载", "更换目标父部门", false));
        }

        // 环检测：新父节点的 path 若在被搬迁节点的子树内，就会形成环
        String movedPath = mapper.selectNodePath(tenantId, movedId);
        String parentPath = mapper.selectNodePath(tenantId, newParentId);
        if (movedPath != null && parentPath != null
                && (parentPath + ".").startsWith(movedPath + ".")) {
            blockings.add(new ChangeDtos.Issue("R06", "BLOCK",
                    "不能把「" + movedName + "」搬到它自己的子孙下（会形成环）",
                    "选择子树之外的父部门", false));
        }
        if (newParentId.equals(movedId)) {
            blockings.add(new ChangeDtos.Issue("R06", "BLOCK", "不能把节点搬到自己下面", null, false));
        }

        // 决策 1：原地搬迁（新父 = 当前父）没有业务意义，且会产生一整棵子树的无效新版本。
        // 必须在提交前拦住，否则执行器要为此写一堆只改事务轴的重复行。
        String currentParentId = mapper.selectNodeParent(tenantId, movedId);
        if (newParentId.equals(currentParentId)) {
            blockings.add(new ChangeDtos.Issue("R16", "BLOCK",
                    "新父部门与当前父部门相同，不需要搬迁",
                    "选择另一个父部门，或取消本次变更", false));
        }

        // LEVEL_CHANGE 的额外契约：一次只允许升/降一级。
        // 为什么用"目标 depth 差"而不是"是不是祖先"：升一级的新父必然是祖先，但降一级的新父
        // 一定不是祖先（在兄弟分支下），用"同一分支"会把降级全堵死。
        // 行业务上真正要防的是"一次跳好几级"——跨级时 path 与汇报线会一次变太多，HR 难以复核。
        if (oneLevelOnly) {
            Integer movedDepth = mapper.selectNodeDepth(tenantId, movedId);
            Integer parentDepth = mapper.selectNodeDepth(tenantId, newParentId);
            if (movedDepth != null && parentDepth != null) {
                int targetDepth = parentDepth + 1;
                int delta = targetDepth - movedDepth;
                if (Math.abs(delta) != 1) {
                    blockings.add(new ChangeDtos.Issue("R17", "BLOCK",
                            "层级调整一次只能升/降一级（当前 depth=" + movedDepth
                                    + "，目标 depth=" + targetDepth + "）",
                            "跨级调整请改用「搬迁」（MOVE）；一次一级请分多次提交", false));
                }
            }
        }

        int descendants = movedPath == null ? 0 : mapper.countDescendants(tenantId, movedPath, movedId);
        int people = mapper.countActiveAssignments(tenantId, movedId);

        if (descendants > 0) {
            infos.add(new ChangeDtos.Issue("R15", "INFO",
                    "该部门有 " + descendants + " 个子孙节点。搬迁会把它们的 ltree 路径与层级全部重算——"
                            + "这是本平台风险最高的操作，执行前请确认已备份", null, false));
        }
        infos.add(new ChangeDtos.Issue("R13", "INFO",
                "条线（虚线/矩阵）汇报不会自动重排，搬迁后需人工确认", null, false));
        if (people > 0) {
            infos.add(new ChangeDtos.Issue("R14", "INFO",
                    "该部门有 " + people + " 人的任职挂在它上面。搬迁改变的是**组织位置**，不是人员归属，"
                            + "这些人不会被迁移，但他们的数据范围会随部门位置变化", null, false));
        }

        long estimatedMs = 500L + descendants * 30L + people * 10L;
        ChangeDtos.Summary summary = new ChangeDtos.Summary(
                people, 0, 0, 0, blockings.size(), estimatedMs);
        return new ChangeDtos.PreviewResult(blockings, warnings, infos, summary, List.of());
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
        return Boolean.TRUE.equals(v) || "t".equals(String.valueOf(v));
    }
}
