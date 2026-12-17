-- =============================================================================
-- V13 · 人员迁移幂等标记（SPLIT 未来生效 / 物化重试）
--
-- 为什么需要：
--   物化重试时，assign 必须能判断"这条任职是否已被本工单迁过"。
--   现有实现只看"当前部门 = 目标 → skipped"，这是位置判断：
--   如果同一个人被别的工单迁到同一目标，会被误判成"本工单已迁"。
--
-- 为什么不用 integration_mapping：
--   其 local_type 枚举不含 ASSIGNMENT，唯一键是 (tenant, external_system, local_id)，
--   不是按 change_id 维度，无法表达 (change_id, assignment_id)。
--
-- 为什么不用 assignment.ext：
--   ext 是业务可写字段，拿它做技术幂等标记会让业务字段承担技术职责。
--
-- 幂等键 = (tenant_id, change_id, assignment_id)
-- =============================================================================

CREATE TABLE IF NOT EXISTS orgauth_assign.assignment_migration_mark (
    tenant_id     VARCHAR(32) NOT NULL,
    change_id     VARCHAR(32) NOT NULL,
    assignment_id VARCHAR(32) NOT NULL,
    migrated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_assignment_migration_mark
        PRIMARY KEY (tenant_id, change_id, assignment_id),
    CONSTRAINT fk_amm_tenant FOREIGN KEY (tenant_id)
        REFERENCES orgauth_core.tenant (tenant_id)
);

CREATE INDEX IF NOT EXISTS idx_amm_change
    ON orgauth_assign.assignment_migration_mark (tenant_id, change_id);

COMMENT ON TABLE orgauth_assign.assignment_migration_mark
    IS '人员迁移幂等标记：同一 (change_id, assignment_id) 只允许成功迁移一次；物化重试据此跳过';
COMMENT ON COLUMN orgauth_assign.assignment_migration_mark.tenant_id     IS '租户ID';
COMMENT ON COLUMN orgauth_assign.assignment_migration_mark.change_id     IS '变更工单ID（幂等键的一半）';
COMMENT ON COLUMN orgauth_assign.assignment_migration_mark.assignment_id IS '任职ID（跨版本不变）';
COMMENT ON COLUMN orgauth_assign.assignment_migration_mark.migrated_at   IS '迁移成功时间（含时区）';

-- 与其它业务表一致：FORCE RLS + 租户策略，应用角色可读写但不许删除
ALTER TABLE orgauth_assign.assignment_migration_mark ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_assign.assignment_migration_mark FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_assignment_migration_mark_tenant
    ON orgauth_assign.assignment_migration_mark;
CREATE POLICY p_assignment_migration_mark_tenant
    ON orgauth_assign.assignment_migration_mark
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE ON orgauth_assign.assignment_migration_mark TO orgauth_app;
