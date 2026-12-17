-- =============================================================================
-- V12 · 变更物化租约（SPLIT 未来生效）
--
-- 为什么需要：
--   现有物化器是"一个租户一个事务"，SPLIT 要在物化时调用 assign 的人员迁移接口。
--   HTTP 不能放在数据库事务里（最长 30s，期间持连接/锁），因此改成：
--     短事务认领 → 事务外迁人 → 短事务收尾。
--
-- materializing_at 是"租约"而不是布尔标记：
--   进程崩溃后布尔标记会永久卡住；租约超过 10 分钟可被其他实例重新认领。
--
-- 设计见 platform/docs/契约/SPLIT未来生效物化_设计_v1.0.md
-- =============================================================================

ALTER TABLE orgauth_org.org_change_event
    ADD COLUMN IF NOT EXISTS materializing_at TIMESTAMPTZ NULL;

COMMENT ON COLUMN orgauth_org.org_change_event.materializing_at
    IS '物化租约：非空表示某实例正在物化；超过 10 分钟视为过期，可被其他实例重新认领';

CREATE INDEX IF NOT EXISTS idx_oce_materializing
    ON orgauth_org.org_change_event (materializing_at)
    WHERE materializing_at IS NOT NULL;
