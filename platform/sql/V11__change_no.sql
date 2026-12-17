-- =============================================================================
-- V11 · 变更工单单号落库
--
-- 背景（2026-11-06）：
--   V1..V10 里 org_change_event 没有 change_no 列，提交接口与列表接口都靠"现场派生"：
--       CHG-<生效日>-<ID后6位>
--   派生有三个问题：
--     1. 用户看到的单号无法用于检索（数据库中不存在这个值）
--     2. 派生规则写了两处（提交 + 列表），一旦不一致，同一个工单会有两个号
--     3. 单号无法被外部系统引用（NC 回写、工单系统对接都要一个稳定标识）
--
-- 本迁移只加列 + 回填，不改任何业务逻辑。写入与读取的改造在应用层单独做，
-- 这样"结构变更"与"逻辑变更"可以分开验证、分开回滚。
-- =============================================================================

ALTER TABLE orgauth_org.org_change_event
    ADD COLUMN IF NOT EXISTS change_no VARCHAR(32) NULL;

COMMENT ON COLUMN orgauth_org.org_change_event.change_no IS
    '展示用单号，格式 CHG-yyyyMMdd-<ID后6位>；提交时生成并落库，此后不可变';

-- 回填历史数据：与列表接口此前的派生规则保持一致，保证新旧数据同号
-- FORCE RLS：回填必须临时提升到 BYPASSRLS 角色，否则静默 0 行
SET ROLE orgauth_sys;
UPDATE orgauth_org.org_change_event
   SET change_no = 'CHG-' || to_char(effect_date, 'YYYYMMDD') || '-'
                   || right(change_id, 6)
 WHERE change_no IS NULL;
RESET ROLE;

-- 建立唯一约束：单号必须唯一，否则"按单号查"会命中两张单
CREATE UNIQUE INDEX IF NOT EXISTS uk_org_change_no
    ON orgauth_org.org_change_event (tenant_id, change_no)
    WHERE change_no IS NOT NULL;

-- 按单号检索用（回写、对账、客服查单）
CREATE INDEX IF NOT EXISTS idx_oce_change_no
    ON orgauth_org.org_change_event (change_no);
