-- =============================================================================
-- V35 · 岗位授权载体（ADR-019 / v1.6）
--
-- 只增不改；幂等（run-all.ps1 可重复执行）。
-- 不新增业务表 ⇒ 业务表总数仍为 57、RLS 仍为 53（verify.sql 有反向断言）。
--
-- 变更：
--   ① role_assignment.carrier_type CHECK 增加机制值 POSITION（NOT VALID + VALIDATE）
--   ② authz_assignment_snapshot 增加 position_id（判定路径唯一的"取岗位"入口，不跨 schema）
--   ③ authz_decision_log 增加 position_id / grant_sources（可解释"这条 ALLOW 是任职给的还是岗位给的"）
--   ④ 双角色授权（最小权限）
--   ⑤ 自检（只断言结构，不改数据）
-- =============================================================================

SET search_path = orgauth_authz, orgauth_core, public;

-- -----------------------------------------------------------------------------
-- ① 载体枚举加值（机制值；ADR-014 R4 的变更单即 ADR-019）
--    NOT VALID + VALIDATE：避免 ADD CONSTRAINT 期间的整表校验锁。
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.role_assignment DROP CONSTRAINT IF EXISTS ck_ra_carrier_type;
ALTER TABLE orgauth_authz.role_assignment
    ADD CONSTRAINT ck_ra_carrier_type
    CHECK (carrier_type IN ('ASSIGNMENT', 'ORG_MEMBERSHIP', 'POSITION')) NOT VALID;
ALTER TABLE orgauth_authz.role_assignment VALIDATE CONSTRAINT ck_ra_carrier_type;
RESET lock_timeout;

COMMENT ON COLUMN orgauth_authz.role_assignment.carrier_type
    IS '载体类型枚举：ASSIGNMENT-任职 / ORG_MEMBERSHIP-虚拟成员 / POSITION-岗位（v1.6，ADR-019），写入即锁定';
COMMENT ON COLUMN orgauth_authz.role_assignment.carrier_id
    IS '载体ID：assignment_id / membership_id / position_id（按 carrier_type 解释），写入即锁定';

-- -----------------------------------------------------------------------------
-- ② 判定快照补 position_id（判定路径唯一的"取岗位"入口；不跨 schema）
--    幂等：ADD COLUMN IF NOT EXISTS 是 catalog-only，仍限等锁。
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_assignment_snapshot
    ADD COLUMN IF NOT EXISTS position_id VARCHAR(32) NULL;
RESET lock_timeout;

-- 影响预览 / 管理端「该岗位在岗 N 人」用；判定不用此索引
CREATE INDEX IF NOT EXISTS idx_aas_position
    ON orgauth_authz.authz_assignment_snapshot (tenant_id, position_id)
    WHERE transaction_to = 'infinity'::timestamptz;

COMMENT ON COLUMN orgauth_authz.authz_assignment_snapshot.position_id
    IS 'TD-007+ADR-019：任职的岗位ID（可空）。由 ASSIGNMENT 事件 payload 的 assignment.position_id 写入；为空=该任职无岗位授权来源（不继承、不猜测）。历史行由 ops 回填。';

-- -----------------------------------------------------------------------------
-- ③ 决策日志补两列（可空；catalog-only；带等锁，同 V22/V31/V32）
-- -----------------------------------------------------------------------------
SET lock_timeout = '3s';
ALTER TABLE orgauth_authz.authz_decision_log
    ADD COLUMN IF NOT EXISTS position_id   VARCHAR(32) NULL,
    ADD COLUMN IF NOT EXISTS grant_sources JSONB       NULL;
RESET lock_timeout;

CREATE INDEX IF NOT EXISTS idx_adl_position
    ON orgauth_authz.authz_decision_log (tenant_id, created_at DESC)
    WHERE position_id IS NOT NULL;

COMMENT ON COLUMN orgauth_authz.authz_decision_log.position_id
    IS 'ADR-019：本次判定所用会话任职的 position_id（可空；空=该任职无岗位授权来源）。';
COMMENT ON COLUMN orgauth_authz.authz_decision_log.grant_sources
    IS '本轮命中的授权来源集合，如 ["ASSIGNMENT","POSITION"]；用于回答"这条 ALLOW 是任职给的还是岗位给的"。';

-- -----------------------------------------------------------------------------
-- ④ 双角色授权（幂等重申；V7 的默认权限已覆盖，但不依赖）
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.role_assignment            TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.role_assignment            TO orgauth_migrator;
GRANT SELECT, INSERT         ON orgauth_authz.authz_assignment_snapshot  TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.authz_assignment_snapshot  TO orgauth_migrator;
GRANT SELECT                 ON orgauth_authz.role_assignment            TO orgauth_audit;
GRANT SELECT                 ON orgauth_authz.authz_assignment_snapshot  TO orgauth_audit;

-- -----------------------------------------------------------------------------
-- ⑤ 自检（只断言结构，不改数据）
-- -----------------------------------------------------------------------------
DO $do$
DECLARE v_ok boolean;
BEGIN
    SELECT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ra_carrier_type'
                      AND conrelid = 'orgauth_authz.role_assignment'::regclass
                      AND pg_get_constraintdef(oid) LIKE '%POSITION%')
      INTO v_ok;
    IF NOT v_ok THEN RAISE EXCEPTION 'V35 自检失败：ck_ra_carrier_type 未含 POSITION'; END IF;

    SELECT c.relrowsecurity AND c.relforcerowsecurity INTO v_ok
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_authz' AND c.relname = 'role_assignment';
    IF v_ok IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'V35 自检失败：role_assignment 的 RLS 未同时 ENABLE+FORCE';
    END IF;

    -- 唯一当前行索引必须仍在：加载体值不得顺手放宽去重
    IF NOT EXISTS (SELECT 1 FROM pg_indexes
                    WHERE schemaname = 'orgauth_authz'
                      AND indexname  = 'uk_role_assignment_current') THEN
        RAISE EXCEPTION 'V35 自检失败：uk_role_assignment_current 丢失';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'orgauth_authz'
                      AND table_name = 'authz_assignment_snapshot'
                      AND column_name = 'position_id') THEN
        RAISE EXCEPTION 'V35 自检失败：authz_assignment_snapshot.position_id 缺失';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'orgauth_authz'
                      AND table_name = 'authz_decision_log'
                      AND column_name = 'grant_sources') THEN
        RAISE EXCEPTION 'V35 自检失败：authz_decision_log.grant_sources 缺失';
    END IF;
END
$do$;
