-- =============================================================================
-- V32 · 授权关系上的周期性时间窗（v1.3 S2｜时间窗授权）
--
-- 依据：ADR-014 E4（ConditionEvaluator，求值失败一律 false）
--
-- 存规则，不存展开行：
--   时间窗是"某人×角色×组织×时间窗表达式"这条授权关系上的**规则**，
--   不是按天/按班次生成的一批授权记录。客户场景若按天展开是每天 1.7 万条、
--   一年 620 万行；本迁移只加一个可空 JSONB 列，行数与时间无关。
--
-- 为什么挂在 role_assignment 而不是 scope_policy：
--   1) 时间窗属于"授权关系"（谁在什么时间因哪个角色获得权限），不属于可复用的
--      数据范围策略。scope_policy 被角色共享，挂在那里会把"某个人的班次"变成
--      "该角色所有持有人的班次"，无法表达"同角色不同人不同时间窗"。
--   2) role_assignment 是 /check 判定时按 assignment_id 已经点查的那一行，
--      按授权关系求值不需要新增表、不需要新增 join，也不产生任何展开行。
--   3) role_assignment 已带 valid_from/valid_to（授权有效期）；time_window 是
--      其上的"日/周周期"规则，两者互补，不互相替代。
--
-- 表达式（JSON 对象，不是字符串 DSL，不引入表达式解析器；由
-- TimeWindowConditionEvaluator 只读解释）：
--   {"tz":"Asia/Shanghai",
--    "windows":[{"days":["MON","TUE","WED","THU","FRI"],"from":"08:00","to":"20:00"}]}
--   - days 可省略 = 每天；支持跨零点（from > to，如 22:00-06:00，按开始日归属）
--   - 非法结构 / 缺字段 / 非法时区 → 求值 false（收紧），不是跳过、不是放行
--
-- 设计约束（与 V22/V27/V31 一致）：
--   · 只加可空列，不改任何现有列的类型与语义（只增不改）
--   · run-all.ps1 可能重复执行，本文件必须幂等
--   · PG 的 ADD CONSTRAINT 不支持 IF NOT EXISTS，必须用 DO 块判存在
--   · 判定结果不依赖本列：列为 NULL 时行为与 v1.2 完全一致（回归基线）
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 1. 加列（带超时保护）
--    ADD COLUMN 是 catalog-only，但 role_assignment 是判定热路径表，
--    仍然限制等锁时间，避免迁移被长事务拖住。
-- ---------------------------------------------------------------------------
SET lock_timeout = '3s';

ALTER TABLE orgauth_authz.role_assignment
    ADD COLUMN IF NOT EXISTS time_window JSONB NULL;

RESET lock_timeout;

-- ---------------------------------------------------------------------------
-- 2. 形态约束（NOT VALID，幂等）
--    time_window 必须是 JSON 对象或 NULL。不约束对象内部字段：
--    表达式结构属于 L2 实现（TimeWindowConditionEvaluator）的契约，
--    用 DDL CHECK 锁死字段会把"实现演进"变成"改内核 DDL"。
-- ---------------------------------------------------------------------------
DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_ra_time_window_shape'
          AND conrelid = 'orgauth_authz.role_assignment'::regclass
    ) THEN
        ALTER TABLE orgauth_authz.role_assignment
            ADD CONSTRAINT ck_ra_time_window_shape
            CHECK (time_window IS NULL OR jsonb_typeof(time_window) = 'object')
            NOT VALID;
    END IF;
END
$do$;

-- ---------------------------------------------------------------------------
-- 3. 注释（供排障与 DBA 阅读）
-- ---------------------------------------------------------------------------
COMMENT ON COLUMN orgauth_authz.role_assignment.time_window
    IS '周期性时间窗规则（JSONB，可空）：{"tz":"Asia/Shanghai","windows":[{"days":["MON",...],"from":"08:00","to":"20:00"}]}。存规则不存展开行；判定按 as_of 实时求值；NULL=无时间窗（行为同 v1.2）。非法/求值失败=false（收紧）。';

-- ---------------------------------------------------------------------------
-- 4. 双角色授权（幂等）
--    V7 的 DEFAULT PRIVILEGES 覆盖此后新建的表，但本迁移只加列；
--    这里显式重申，避免"表权限被后续 REVOKE 后加列看起来成功、实际只读角色不可见"。
--    双角色沿用 V25 约定：orgauth_app（运行期）与 orgauth_migrator（迁移/回填）各一份；
--    orgauth_audit：排障只读。只授 SELECT/INSERT/UPDATE，不授 DELETE/TRUNCATE。
-- ---------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.role_assignment TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.role_assignment TO orgauth_migrator;
GRANT SELECT ON orgauth_authz.role_assignment TO orgauth_audit;

-- ---------------------------------------------------------------------------
-- 5. 迁移自检（只断言结构，不改数据）
--    RLS 是表级属性，加列不会关闭；这里仍显式断言 ENABLE+FORCE 都在，
--    防止"为了加列临时 DISABLE RLS 后忘记恢复"的部署事故。
-- ---------------------------------------------------------------------------
DO $do$
DECLARE
    v_rls boolean;
BEGIN
    SELECT c.relrowsecurity AND c.relforcerowsecurity INTO v_rls
      FROM pg_class c
      JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'orgauth_authz'
       AND c.relname = 'role_assignment';

    IF v_rls IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'V32 自检失败：role_assignment 的 RLS 未同时 ENABLE+FORCE';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'orgauth_authz'
          AND table_name = 'role_assignment'
          AND column_name = 'time_window'
          AND data_type = 'jsonb'
    ) THEN
        RAISE EXCEPTION 'V32 自检失败：role_assignment.time_window 未按 jsonb 落地';
    END IF;
END
$do$;
