-- =============================================================================
-- V41 · 审批回调：审批回调 + 临时授权载体
--
-- 契约依据：check契约_v2.0_设计.md §5.3（v2.5 增量）
--
-- 变更：
--   ① approval_ticket 补列：param_digest / grant_role_id / grant_role_assignment_id
--      + 审计用快照（row_filters / param_constraints，**不参与判定**，见 §5.3.6-1）
--   ② role_assignment 补列 source（审计反查：这条授权是谁给的）
--   ③ ck_ra_carrier_type 放开到 APPROVAL_TICKET（NOT VALID + VALIDATE）
--   ④ 动作目录登记 approval:decide（与 V37 同一写法，否则审批人一律 403）
--   ⑤ 审批回调所需的查询索引；自检
--
-- 两个已定口径（写在这里，免得下一个人猜）：
--   · V40 已有 decided_by / decided_at / decision_reason —— **不重复建 reject_reason**，
--     通过/驳回的理由统一写 decision_reason（避免两个近义列并存）。
--   · row_filters / param_constraints 快照**只做审计**：§5.3.6 规定临时授权不注入范围，
--     范围永远按当前组织与授权重算。留它们是为了回答"当时批准时看到的是什么范围"。
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

SET lock_timeout = '3s';

-- -----------------------------------------------------------------------------
-- ① approval_ticket 补列
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.approval_ticket
    ADD COLUMN IF NOT EXISTS param_digest            VARCHAR(64) NULL,
    ADD COLUMN IF NOT EXISTS grant_role_id           VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS grant_role_assignment_id VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS row_filters             JSONB       NULL,
    ADD COLUMN IF NOT EXISTS param_constraints       JSONB       NULL;

COMMENT ON COLUMN orgauth_authz.approval_ticket.param_digest
    IS '工具参数的规范化摘要（SHA-256）；与 request_fingerprint 一起构成"批的是这件事"的判定依据。参数变了即不命中';
COMMENT ON COLUMN orgauth_authz.approval_ticket.grant_role_id
    IS '建单时选定的角色（确定性选法见契约 §5.3.6）；批准时用它写临时授权，不重算';
COMMENT ON COLUMN orgauth_authz.approval_ticket.grant_role_assignment_id
    IS '批准后写的临时授权行（role_assignment.role_assignment_id）；未批准为 NULL';
COMMENT ON COLUMN orgauth_authz.approval_ticket.row_filters
    IS '审计用：建单时判定给出的 row_filters 快照。**不参与判定**（§5.3.6：范围按当前重算）';
COMMENT ON COLUMN orgauth_authz.approval_ticket.param_constraints
    IS '审计用：建单时判定给出的 param_constraints 快照。**不参与判定**';

-- 审批授权来源的查找索引：按"主体 + 动作 + 资源 + 参数摘要"找有效工单
CREATE INDEX IF NOT EXISTS idx_approval_ticket_lookup
    ON orgauth_authz.approval_ticket
       (tenant_id, subject_party_id, action_code, resource_id, param_digest)
    WHERE status = 'APPROVED';

-- 按临时授权行反查工单（对账用）
CREATE INDEX IF NOT EXISTS idx_approval_ticket_grant
    ON orgauth_authz.approval_ticket (tenant_id, grant_role_assignment_id)
    WHERE grant_role_assignment_id IS NOT NULL;

-- -----------------------------------------------------------------------------
-- ② role_assignment 补 source（审计：这条授权是普通分配还是审批给的）
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.role_assignment
    ADD COLUMN IF NOT EXISTS source VARCHAR(64) NULL;

COMMENT ON COLUMN orgauth_authz.role_assignment.source
    IS '授权来源标记（审批闸门b）：普通分配为 NULL；审批临时授权为 ''APPROVAL:<ticket_id>''，便于审计反查';

-- -----------------------------------------------------------------------------
-- ③ carrier_type 放开到 APPROVAL_TICKET
--    现值来自 V35：ASSIGNMENT / ORG_MEMBERSHIP / POSITION
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.role_assignment DROP CONSTRAINT IF EXISTS ck_ra_carrier_type;
ALTER TABLE orgauth_authz.role_assignment
    ADD CONSTRAINT ck_ra_carrier_type
    CHECK (carrier_type IN ('ASSIGNMENT', 'ORG_MEMBERSHIP', 'POSITION', 'APPROVAL_TICKET')) NOT VALID;
ALTER TABLE orgauth_authz.role_assignment VALIDATE CONSTRAINT ck_ra_carrier_type;

RESET lock_timeout;

-- -----------------------------------------------------------------------------
-- ④ 动作目录：approval:decide（T-SYSTEM，平台基线；业务租户由各自夹具登记）
--    没有它，审批人校验会因"该 permission 不存在"一律 403。
-- -----------------------------------------------------------------------------
-- 动作目录属于 T-SYSTEM；FORCE RLS 下必须显式声明租户上下文
SET app.current_tenant = 'T-SYSTEM';
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list, is_active,
     created_by, updated_by)
SELECT 'RT-APPROVAL-00000000000000000001', 'T-SYSTEM', 'approval', '审批',
       '["decide"]'::jsonb, TRUE, 'SYSTEM', 'SYSTEM'
 WHERE NOT EXISTS (SELECT 1 FROM orgauth_authz.resource_type
                    WHERE resource_type_id = 'RT-APPROVAL-00000000000000000001');

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name, is_active,
     created_by, updated_by)
SELECT 'P-APPROVAL-DECIDE-0001', 'T-SYSTEM', 'RT-APPROVAL-00000000000000000001',
       'approval:decide', '审批-决策', TRUE, 'SYSTEM', 'SYSTEM'
 WHERE NOT EXISTS (SELECT 1 FROM orgauth_authz.permission
                    WHERE permission_id = 'P-APPROVAL-DECIDE-0001');

-- -----------------------------------------------------------------------------
-- ⑤ 自检
-- -----------------------------------------------------------------------------
DO $do$
DECLARE v_cnt integer;
BEGIN
    SELECT count(*) INTO v_cnt
      FROM information_schema.columns
     WHERE table_schema = 'orgauth_authz' AND table_name = 'approval_ticket'
       AND column_name IN ('param_digest', 'grant_role_id', 'grant_role_assignment_id',
                           'row_filters', 'param_constraints');
    IF v_cnt <> 5 THEN
        RAISE EXCEPTION 'V41 自检失败：approval_ticket 新列不全（期望 5，实际 %）', v_cnt;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'orgauth_authz'
                      AND table_name = 'role_assignment' AND column_name = 'source') THEN
        RAISE EXCEPTION 'V41 自检失败：role_assignment.source 缺失';
    END IF;

    SELECT count(*) INTO v_cnt
      FROM pg_constraint k
     WHERE k.conname = 'ck_ra_carrier_type'
       AND k.conrelid = 'orgauth_authz.role_assignment'::regclass
       AND pg_get_constraintdef(k.oid) LIKE '%APPROVAL_TICKET%'
       AND k.convalidated;
    IF v_cnt <> 1 THEN
        RAISE EXCEPTION 'V41 自检失败：ck_ra_carrier_type 未含 APPROVAL_TICKET 或未 VALIDATE';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM orgauth_authz.permission
                    WHERE permission_id = 'P-APPROVAL-DECIDE-0001'
                      AND permission_code = 'approval:decide') THEN
        RAISE EXCEPTION 'V41 自检失败：approval:decide 未登记';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_indexes
                    WHERE schemaname = 'orgauth_authz'
                      AND indexname = 'idx_approval_ticket_lookup') THEN
        RAISE EXCEPTION 'V41 自检失败：idx_approval_ticket_lookup 缺失';
    END IF;
END
$do$;
RESET app.current_tenant;
