-- =============================================================================
-- OrgAuth· V9 · 卫士（Gate 1 Q4 裁决 + U01 编码永不复用）
--
-- 性质：add-only 窗口内的正式迁移（2026-11-06 起）。不含表结构变更，只新增两条防线。
-- 前置：V1-V8 已执行（依赖 orgauth_org.org_unit / orgauth_assign.org_membership）。
-- 幂等：全部 IF NOT EXISTS / OR REPLACE / DROP TRIGGER IF EXISTS，可重复执行。
--
-- 为什么要有这一版：
--   · UAT-2（虚拟域隔离）原先只存在于测试夹具的"提案脚本"里，生产 DDL 没有落点，
--     等于一条本期范围永远只能验服务层返回值。
--   · U01「组织编码永不复用」用部分唯一索引只能保证"当前行唯一"，历史行在索引之外，
--     撤销后编码理论上可被新组织抢走 —— 靠服务层自觉不算防线。
--     本版用一张只增不删的登记表把它变成数据库硬约束。
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. 组织编码登记表（只增不删，永不物理删除）
--
-- 设计说明：
--   · 主键 (tenant_id, org_code) 天然承担"同租户内编码只能出现一次"的约束；
--   · first_org_unit_id 记录首次占用者，用于区分"同实体的新版本"与"他人抢占"；
--   · 【刻意不开 RLS】本表是唯一性簿记，不含任何人员信息；若开启 RLS，
--     则任何未设置 app.current_tenant 的会话（迁移、后台 Job、触发器等）
--     插入 org_unit 时都会因策略判定失败而整条中断 —— 用一个数据隔离手段
--     换来一个更难排查的故障面，不划算。数据敏感性由"无 PII"承担。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_org.org_code_registry (
    tenant_id         VARCHAR(32) NOT NULL,
    org_code          VARCHAR(64) NOT NULL,
    first_org_unit_id VARCHAR(32) NOT NULL,
    registered_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_org_code_registry PRIMARY KEY (tenant_id, org_code)
);

COMMENT ON TABLE  orgauth_org.org_code_registry IS '组织编码登记表（V9）：只增不删，保证「组织编码永不复用」；撤销后编码仍被占用。不含 PII，故刻意不开 RLS';
COMMENT ON COLUMN orgauth_org.org_code_registry.tenant_id         IS '租户ID';
COMMENT ON COLUMN orgauth_org.org_code_registry.org_code          IS '组织编码（租户内全局唯一、永不复用）';
COMMENT ON COLUMN orgauth_org.org_code_registry.first_org_unit_id IS '首次占用该编码的组织ID；用于区分「同实体的新版本」与「他人抢占」';
COMMENT ON COLUMN orgauth_org.org_code_registry.registered_at     IS '首次登记时间';

-- 回填：把历史所有版本行的编码都登记进去（DISTINCT 去掉同一实体的多个版本）
INSERT INTO orgauth_org.org_code_registry (tenant_id, org_code, first_org_unit_id)
SELECT DISTINCT ON (u.tenant_id, u.org_code)
       u.tenant_id, u.org_code, u.org_unit_id
  FROM orgauth_org.org_unit u
 ORDER BY u.tenant_id, u.org_code, u.version_no
ON CONFLICT (tenant_id, org_code) DO NOTHING;

-- -----------------------------------------------------------------------------
-- 2. 编码复用守卫（BEFORE INSERT）：他人占用同一编码 → 拒绝
--
-- 与"部分唯一索引 uk_org_unit_code"的分工：
--   · 部分唯一索引：同一时刻只能有一个「当前行」使用该编码（防止并发插入两份当前行）；
--   · 本触发器：即使旧行已闭合（历史行），编码也不允许被别的组织再次使用。
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION orgauth_org.fn_guard_org_code_reuse() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_owner VARCHAR(32);
BEGIN
    SELECT r.first_org_unit_id INTO v_owner
      FROM orgauth_org.org_code_registry r
     WHERE r.tenant_id = NEW.tenant_id
       AND r.org_code  = NEW.org_code;

    IF v_owner IS NOT NULL AND v_owner <> NEW.org_unit_id THEN
        RAISE EXCEPTION '组织编码不可复用: % 已被组织 % 占用（租户 %）', NEW.org_code, v_owner, NEW.tenant_id
            USING ERRCODE = '23505';
    END IF;

    INSERT INTO orgauth_org.org_code_registry (tenant_id, org_code, first_org_unit_id)
    VALUES (NEW.tenant_id, NEW.org_code, NEW.org_unit_id)
    ON CONFLICT (tenant_id, org_code) DO NOTHING;

    RETURN NEW;
END $$;

COMMENT ON FUNCTION orgauth_org.fn_guard_org_code_reuse() IS 'V9：组织编码永不复用守卫（BEFORE INSERT 登记 + 占用冲突拒绝）';

DROP TRIGGER IF EXISTS trg_guard_org_code_reuse ON orgauth_org.org_unit;
CREATE TRIGGER trg_guard_org_code_reuse
    BEFORE INSERT ON orgauth_org.org_unit
    FOR EACH ROW EXECUTE FUNCTION orgauth_org.fn_guard_org_code_reuse();

-- -----------------------------------------------------------------------------
-- 3. G-1 虚拟域隔离（Gate 1 Q4 裁决：UAT-2 下沉为触发器）
--
-- 规则：org_membership.org_unit_id 指向的节点，org_nature 不得为 'EMPLOYMENT'。
-- 只用一条判断，不额外看 legal_entity_id —— 带不带发薪主体不是"能不能挂成员"的依据。
-- 为什么这条要下沉到数据库：违反后是"数据模型被污染"，且不会报错、不会暴露，
-- 只能靠日后对账发现；规则又极简，触发器的维护成本可以接受。
-- （G-2 撤销拦截、G-3 视图合法性已明确不下沉，见 Q4 裁决。）
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION orgauth_assign.fn_membership_not_employment() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_nature VARCHAR(16);
BEGIN
    SELECT u.org_nature INTO v_nature
      FROM orgauth_org.org_unit u
     WHERE u.org_unit_id = NEW.org_unit_id
       AND u.tenant_id   = NEW.tenant_id
       AND u.transaction_to = 'infinity'::timestamptz;

    IF v_nature IS NULL THEN
        RAISE EXCEPTION 'org_membership 指向的节点不存在或当前认知行缺失: %', NEW.org_unit_id
            USING ERRCODE = '23503';
    END IF;

    IF v_nature = 'EMPLOYMENT' THEN
        RAISE EXCEPTION '虚拟域隔离: org_membership 不得绑定 EMPLOYMENT 节点(%)，该节点为实体发薪主体', NEW.org_unit_id
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END $$;

COMMENT ON FUNCTION orgauth_assign.fn_membership_not_employment() IS 'V9：虚拟域隔离守卫（UAT-2 的数据库落点）';

DROP TRIGGER IF EXISTS trg_membership_not_employment ON orgauth_assign.org_membership;
CREATE TRIGGER trg_membership_not_employment
    BEFORE INSERT OR UPDATE OF org_unit_id, tenant_id
    ON orgauth_assign.org_membership
    FOR EACH ROW EXECUTE FUNCTION orgauth_assign.fn_membership_not_employment();
