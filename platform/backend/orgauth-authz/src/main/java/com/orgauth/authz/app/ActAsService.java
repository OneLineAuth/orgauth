package com.orgauth.authz.app;

import com.orgauth.authz.infra.ActAsCandidateRow;
import com.orgauth.authz.infra.ActAsMapper;
import com.orgauth.common.audit.AuditTrail;
import com.orgauth.common.error.AuthErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.tenant.TenantContext;
import com.orgauth.common.web.AdminAuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 管理员代看（Act as）：选择器、目标校验、切换审计。
 *
 * <p><b>这不是多账号登录</b>：管理员令牌不变，只新增一个"以目标人员身份看"的会话事实。
 * 开关、角色边界、目标可见范围、审计都在这里收口。</p>
 *
 * <p><b>不放大权限</b>：本类只回答"能不能以某人身份看"和"那个人是谁"，
 * 从不为目标人员合成、合并或借用管理员的任何授权；判定仍由
 * {@link AuthorizationAppService} 按目标人员自己的任职/角色/范围策略完成。</p>
 */
@Service
public class ActAsService {

    private static final Logger log = LoggerFactory.getLogger(ActAsService.class);

    /** 与前端组织视图默认值一致；仅用于计算管理员"能看哪些组织"。 */
    private static final String ADMIN_VIEW_CODE = "ADMIN";

    private final ActAsMapper mapper;
    private final VisibleOrgsService visibleOrgsService;
    private final AuditTrail auditTrail;
    private final AdminAuthProperties properties;

    public ActAsService(ActAsMapper mapper, VisibleOrgsService visibleOrgsService,
                        AuditTrail auditTrail, AdminAuthProperties properties) {
        this.mapper = mapper;
        this.visibleOrgsService = visibleOrgsService;
        this.auditTrail = auditTrail;
        this.properties = properties;
    }

    public boolean enabled() {
        return properties.isActAsEnabled();
    }

    /** 某人主部门 ID（仅展示，不参与判定）。 */
    @Transactional(readOnly = true)
    public String primaryOrgUnitId(String partyId) {
        return mapper.selectPrimaryOrgUnitId(TenantContext.require(), partyId);
    }

    /**
     * 选择器：只列出管理员有权查看的人。
     *
     * <p>管理员为全域（{@code reason=ALL}）时返回全部在职人员；非全域管理员按
     * {@code org:read} 的可见组织过滤——目标人员任一当前任职组织可见即保留。
     * 这是"可见范围"的复用，不是第二套权限规则。</p>
     */
    @Transactional(readOnly = true)
    public Candidates candidates(String adminPartyId) {
        if (!enabled()) {
            return new Candidates(false, List.of(), adminPartyId, null);
        }
        VisibleScope scope = visibleScope(adminPartyId);
        List<Candidate> out = new ArrayList<>();
        for (ActAsCandidateRow row : mapper.selectCandidates(TenantContext.require())) {
            if (row.getPartyId() == null || row.getPartyId().equals(adminPartyId)) {
                continue;
            }
            if (!scope.allows(row.getOrgUnitIdsCsv())) {
                continue;
            }
            out.add(new Candidate(row.getPartyId(), row.getPartyName(),
                    row.getPrimaryOrgUnitId(), row.getAssignmentCount()));
        }
        return new Candidates(true, out, adminPartyId, null);
    }

    /**
     * 请求头场景的目标校验：目标必须存在、启用，且落在管理员可见范围内。
     *
     * <p>失败一律 403（不区分"不存在"与"不可见"），避免把人员目录变成探测接口。</p>
     */
    @Transactional(readOnly = true)
    public Candidate requireTarget(String adminPartyId, String targetPartyId) {
        String target = targetPartyId == null ? null : targetPartyId.trim();
        if (target == null || target.isEmpty()) {
            throw forbidden("X-Act-As 不能为空");
        }
        String name = mapper.selectActivePartyName(TenantContext.require(), target);
        if (name == null) {
            throw forbidden("目标人员不存在或已停用");
        }
        String orgIds = mapper.selectCurrentOrgUnitIds(TenantContext.require(), target);
        if (!visibleScope(adminPartyId).allows(orgIds)) {
            throw forbidden("目标人员不在当前管理员的可见范围内");
        }
        return new Candidate(target, name,
                mapper.selectPrimaryOrgUnitId(TenantContext.require(), target),
                countAssignments(orgIds));
    }

    /**
     * 执行一次切换并写审计。
     *
     * @param fromPartyId 切换前身份（进入时=管理员，退出时=目标人员）
     * @param toPartyId   切换后身份（进入时=目标人员，退出时=管理员）
     * @param mode        {@code ENTER} / {@code EXIT}
     */
    @Transactional
    public SwitchResult switchAndAudit(String adminPartyId, String fromPartyId, String toPartyId,
                                       String mode, String sourceIp) {
        if (!enabled()) {
            throw new BizException(AuthErrorCode.FORBIDDEN, "身份切换未启用（ORGAUTH_ACT_AS_ENABLED=false）");
        }
        Candidate target;
        if ("EXIT".equals(mode)) {
            // 退出回到管理员：目标就是管理员本人，校验其存在即可，不要求"可见范围"。
            String name = mapper.selectActivePartyName(TenantContext.require(), adminPartyId);
            if (name == null) {
                throw forbidden("管理员人员不存在或已停用");
            }
            target = new Candidate(adminPartyId, name,
                    mapper.selectPrimaryOrgUnitId(TenantContext.require(), adminPartyId), 0);
        } else {
            target = requireTarget(adminPartyId, toPartyId);
        }
        audit(adminPartyId, fromPartyId, toPartyId, mode, sourceIp);
        return new SwitchResult(true, adminPartyId, target.partyId(), target.partyName(),
                target.primaryOrgUnitId(), target.assignmentCount());
    }

    /**
     * 审计 {@code ACT_AS_SWITCH}：操作人=管理员，目标=切换后的 party。
     *
     * <p>审计失败不阻断切换（与登录审计一致），但必须记 WARN 并带够定位信息；
     * 审计行里同时保留 from/to，因此进、出各一条，能直接还原完整会话轨迹。</p>
     */
    private void audit(String adminPartyId, String fromPartyId, String toPartyId,
                       String mode, String sourceIp) {
        try {
            auditTrail.recordAs(adminPartyId, "ACT_AS_SWITCH", "PARTY", toPartyId,
                    null, null,
                    AuditTrail.diff(
                            "mode", mode,
                            "from_party_id", fromPartyId,
                            "to_party_id", toPartyId,
                            "source_ip", sourceIp == null ? "" : sourceIp));
        } catch (Exception e) {
            log.warn("ACT_AS_SWITCH 审计写入失败（不阻断切换）admin={} from={} to={} mode={}",
                    adminPartyId, fromPartyId, toPartyId, mode, e);
        }
    }

    private VisibleScope visibleScope(String adminPartyId) {
        VisibleOrgsService.Result result =
                visibleOrgsService.visible(adminPartyId, "org:read", ADMIN_VIEW_CODE);
        if ("ALL".equals(result.reason())) {
            return new VisibleScope(true, Set.of());
        }
        if (result.orgUnitIds() == null || result.orgUnitIds().isEmpty()) {
            return new VisibleScope(false, Set.of());
        }
        return new VisibleScope(false, new LinkedHashSet<>(result.orgUnitIds()));
    }

    private static int countAssignments(String orgIdsCsv) {
        if (orgIdsCsv == null || orgIdsCsv.isBlank()) return 0;
        // 一个组织可能对应多条任职，这里只用于展示；准确数由选择器 SQL 给出。
        return orgIdsCsv.split(",").length;
    }

    private static BizException forbidden(String detail) {
        return new BizException(AuthErrorCode.FORBIDDEN, detail);
    }

    /** 管理员可见范围：ALL 或具体组织集合。 */
    private record VisibleScope(boolean all, Set<String> orgUnitIds) {

        boolean allows(String orgIdsCsv) {
            if (all) return true;
            if (orgIdsCsv == null || orgIdsCsv.isBlank()) return false;
            for (String id : orgIdsCsv.split(",")) {
                if (orgUnitIds.contains(id.trim())) return true;
            }
            return false;
        }
    }

    public record Candidate(String partyId, String partyName,
                            String primaryOrgUnitId, int assignmentCount) {
    }

    public record Candidates(boolean enabled, List<Candidate> candidates,
                             String adminPartyId, String actingPartyId) {
    }

    public record SwitchResult(boolean enabled, String adminPartyId, String partyId,
                               String partyName, String primaryOrgUnitId, int assignmentCount) {
    }
}
