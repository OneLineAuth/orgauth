-- =============================================================================
-- V10 · 变更工单"物化"标记
--
-- 背景（2026-11-06）：
--   生效日在未来的变更，执行时不应该立刻改组织数据——否则在 [now, 生效日) 期间，
--   实体会出现"旧版本已闭合、新版本未生效"的空窗，任何"当前版本"查询都查不到它。
--   而 DDL 的 X03/部分唯一索引又限制"每个实体只能有一行事务开口"，
--   所以不能靠"两行都开着"绕过。
--
--   唯一自洽的做法：执行时只定状态（EFFECTIVE），数据变更推迟到生效日，
--   由一个物化驱动器（ChangeMaterializer）扫描到期工单并落库。
--   本列记录"数据变更真正落库的时间"，NULL 表示尚未物化。
-- =============================================================================

ALTER TABLE orgauth_org.org_change_event
    ADD COLUMN IF NOT EXISTS materialized_at TIMESTAMPTZ NULL;

COMMENT ON COLUMN orgauth_org.org_change_event.materialized_at IS
    '数据变更实际落库时间；NULL 表示工单已定（EFFECTIVE）但尚未物化，等生效日由驱动器处理';

-- 驱动器每次扫描：EFFECTIVE + 已到生效日 + 未物化
CREATE INDEX IF NOT EXISTS idx_oce_due_materialize
    ON orgauth_org.org_change_event (tenant_id, effect_date)
    WHERE status = 'EFFECTIVE' AND materialized_at IS NULL;
