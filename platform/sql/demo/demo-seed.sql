-- =============================================================================
-- OrgAuth· 演示数据（示例集团 / T-DEMO）
--
-- 目的：用一套可讲清管理逻辑的数据，演示
--   ① 组织层级（集团本部 → 3 家二级单位 → 部门 → 车间/班组，共 30 个节点）
--   ② 非法人机构隔离（电厂A / 电厂B / 新能源公司 3 个隔离单元 + 集团 ROOT）
--   ③ 一人多任职（P-ZHANGWEI：电厂A厂长主职 + 集团燃料部经理兼任）
--   ④ 调岗历史（P-LIULI：集团审计部 → 集团战略部（2025-06）→ 电厂B检修部（2026-04），
--      每段旧任职都保留并已结束，可在人员页/时间轴上回放）
--   ⑤ 集合型授权（火电板块 / 安全生产委员会，含 COLLECTION scope_policy）
--   ⑥ 角色与权限（GROUP_ADMIN / PLANT_MANAGER / SECTOR_LEAD / AUDITOR / DEPT_MANAGER）
--   ⑦ 时间窗（DEPT_MANAGER 岗位授权只在工作日 08:00–18:00 生效）
--   ⑧ 演示管理员 P-DEMO-001：集团综合管理部主任职 + GROUP_ADMIN（全域可见），
--      保证管理员登录后 /auth/me 有角色、有权限、能进系统（末尾有自检）。
--
--   时点口径（2026-11-19 修复，客户一眼能看出的自相矛盾）：
--     组织 org_unit / 层级 org_hierarchy / 岗位 position 的生效基线统一为 2022-01-01，
--     早于全部任职（最早的一条是 2023-01 刘丽进「集团审计部」）。
--     之前三者都是 2026-01-01 才生效，时光机拖到 2024-06-01 就会出现
--     「7 个人在上班，30 个组织和 8 个岗位却都还不存在」——人比他的部门早存在三年，
--     客户会直接问「2024 年这个人在哪个部门上班？」。
--     基线定在 2022-01-01（不是 2020-01-01）：2021-01-01 及更早必须三者同为 0
--     （集团还没成立），否则又变成「2021 年有 30 个部门、8 个岗位、0 个员工」。
--     末尾自检断言会拦住任何「任职早于其组织」的改动。
--
--   演示定稿态（换人演示的起点）：
--     · P-ZHANGWEI 主职 = 电厂A-厂长（POS-PLANTA-MANAGER，OU-PLANTA）
--     · PLANT_MANAGER 配在「电厂A-厂长」岗位上（carrier_type=POSITION），不配给个人
--     · P-DENGKE 主职 = 电厂A-副厂长（POS-PLANTA-DEPUTY，OU-PLANTA）
--     · DEPT_MANAGER 配在「集团安全监察部-安全主管」岗位上（第二类岗位授权样本）
--   这样 demo-reset 从模板重建后，张伟对本厂 ALLOW、邓可（副厂长）DENY，
--   换人时把张伟调走、邓可接任厂长，权限随岗位走。
--
-- 幂等：先清理 T-DEMO 的业务数据，再按稳定业务 ID 重建；
--       集合成员快照（不可变）不删除，重跑时 ON CONFLICT DO NOTHING。
--       重复执行不报错、不重复插入，行数固定。
--
-- 用法：
--   psql -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d orgauth -f demo/demo-seed.sql
--
-- 说明：
--   · 不新建租户，只复用 T-DEMO；
--   · 不写平台代码，只写既有表；
--   · org_hierarchy.path 的 ltree label 只允许 [A-Za-z0-9_]，因此把
--     OU-PLANTA 这类可读 ID 的连字符在 path 中规范化为 OU_PLANTA；
--     child_id / parent_id 与业务 ID 完全一致，讲解时按 ID 对照即可。
-- =============================================================================

SET search_path = orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, public;

BEGIN;

SET LOCAL app.current_tenant = 'T-DEMO';

-- ---------------------------------------------------------------------------
-- 0. 租户与隔离根（不新建租户；ROOT 缺失时补建，fail-closed）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.tenant
    (tenant_id, tenant_name, policy_version, license_status, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('T-DEMO', '示例集团', 1, 'ACTIVE', TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id) DO UPDATE
    SET tenant_name    = EXCLUDED.tenant_name,
        policy_version = 1,
        is_active      = TRUE,
        updated_by     = 'SEED',
        updated_at     = now();

INSERT INTO orgauth_org.isolation_unit
    (isolation_unit_id, tenant_id, unit_code, unit_name,
     parent_unit_id, path, depth, is_root, is_active,
     created_by, created_at, updated_by, updated_at)
SELECT 'IU-ROOT-T-DEMO', 'T-DEMO', 'ROOT', '隔离根单元',
       NULL, 'ROOT'::ltree, 1, TRUE, TRUE,
       'SEED', now(), 'SEED', now()
WHERE NOT EXISTS (
        SELECT 1 FROM orgauth_org.isolation_unit
         WHERE tenant_id = 'T-DEMO' AND is_root)
ON CONFLICT DO NOTHING;

DO $do$
BEGIN
    IF (SELECT count(*) FROM orgauth_org.isolation_unit
         WHERE tenant_id = 'T-DEMO' AND is_root) <> 1 THEN
        RAISE EXCEPTION 'T-DEMO 的 ROOT 隔离单元不唯一，无法继续';
    END IF;
END
$do$;

-- 3 个非法人机构隔离单元（挂在 ROOT 下；unit_id 同时作为 ltree label）
INSERT INTO orgauth_org.isolation_unit
    (isolation_unit_id, tenant_id, unit_code, unit_name,
     parent_unit_id, path, depth, is_root, is_active,
     created_by, created_at, updated_by, updated_at)
SELECT v.unit_id, 'T-DEMO', v.unit_code, v.unit_name,
       r.isolation_unit_id,
       (r.path::text || '.' || v.unit_id)::ltree,
       r.depth + 1, FALSE, TRUE,
       'SEED', now(), 'SEED', now()
  FROM (VALUES
        ('IU_PLANTA',    'PLANTA',    '电厂A隔离单元'),
        ('IU_PLANTB',    'PLANTB',    '电厂B隔离单元'),
        ('IU_NEWENERGY', 'NEWENERGY', '新能源公司隔离单元')
       ) AS v(unit_id, unit_code, unit_name)
  CROSS JOIN (SELECT isolation_unit_id, path, depth
                FROM orgauth_org.isolation_unit
               WHERE tenant_id = 'T-DEMO' AND is_root) r
ON CONFLICT (isolation_unit_id) DO UPDATE
    SET unit_name  = EXCLUDED.unit_name,
        is_active  = TRUE,
        updated_by = 'SEED',
        updated_at = now();

-- ---------------------------------------------------------------------------
-- 1. 清理 T-DEMO 的业务数据（只清本租户；保留租户、隔离单元、集合快照）
-- ---------------------------------------------------------------------------
DELETE FROM orgauth_authz.collection_view_unit_count WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.collection_unit_count      WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.authz_collection_member    WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.authz_collection_rule      WHERE tenant_id = 'T-DEMO';
-- 保留本脚本的两个集合（其成员快照不可变，重跑不能删）；清掉历史临时集合
DELETE FROM orgauth_authz.authz_collection
 WHERE tenant_id = 'T-DEMO'
   AND collection_id NOT IN ('COL-FIRE', 'COL-SAFETY');

DELETE FROM orgauth_authz.field_access_rule        WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.explicit_deny_rule       WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.isolation_penetration_grant WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.role_assignment          WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.role_scope_policy        WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.role_permission          WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.scope_policy             WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.role                     WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.permission               WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.resource_type            WHERE tenant_id = 'T-DEMO';

DELETE FROM orgauth_authz.authz_assignment_snapshot      WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.authz_org_path_snapshot        WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.authz_org_view_snapshot        WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.authz_org_isolation_snapshot   WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_authz.isolation_unit_stat            WHERE tenant_id = 'T-DEMO';

DELETE FROM orgauth_assign.reporting_relationship WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_assign.assignment             WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_assign.org_membership         WHERE tenant_id = 'T-DEMO';

-- 变更工单/发件箱也属于演示环境状态；清掉后前端不会看到指向已删除节点的旧记录
DELETE FROM orgauth_org.org_change_execution_log WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_change_impact_item   WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_change_mapping       WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_change_lock          WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_structure_version    WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_change_event
 WHERE tenant_id = 'T-DEMO' AND parent_change_id IS NOT NULL;
DELETE FROM orgauth_org.org_change_event         WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_core.outbox_message          WHERE tenant_id = 'T-DEMO';

DELETE FROM orgauth_org.org_hierarchy       WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.position            WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_view_definition WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_isolation_membership WHERE tenant_id = 'T-DEMO';
DELETE FROM orgauth_org.org_unit            WHERE tenant_id = 'T-DEMO';

DELETE FROM orgauth_core.party WHERE tenant_id = 'T-DEMO';

-- ---------------------------------------------------------------------------
-- 2. 三个架构视图
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_view_definition
    (view_id, tenant_id, view_code, view_name, allowed_org_natures,
     membership_carrier, participates_in_legal_reporting, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('V-ADMIN-DEMO', 'T-DEMO', 'ADMIN', '行政架构',
     '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', TRUE, TRUE,
     'SEED', now(), 'SEED', now()),
    ('V-FUNCTIONAL-DEMO', 'T-DEMO', 'FUNCTIONAL', '管理架构',
     '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', FALSE, TRUE,
     'SEED', now(), 'SEED', now()),
    ('V-VIRTUAL-DEMO', 'T-DEMO', 'VIRTUAL', '虚拟架构',
     '["VIRTUAL","HYBRID"]'::jsonb, 'ORG_MEMBERSHIP', FALSE, TRUE,
     'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, view_code) DO UPDATE
    SET view_name                      = EXCLUDED.view_name,
        allowed_org_natures            = EXCLUDED.allowed_org_natures,
        membership_carrier             = EXCLUDED.membership_carrier,
        participates_in_legal_reporting = EXCLUDED.participates_in_legal_reporting,
        is_active                      = TRUE,
        updated_by                     = 'SEED',
        updated_at                     = now();

-- 视图快照（/auth/me 与维度下拉读 authz 快照）
INSERT INTO orgauth_authz.authz_org_view_snapshot
    (tenant_id, view_id, view_code, view_name, is_active, source_message_id, synced_at)
SELECT tenant_id, view_id, view_code, view_name, is_active, NULL, now()
  FROM orgauth_org.org_view_definition
 WHERE tenant_id = 'T-DEMO'
ON CONFLICT (tenant_id, view_id) DO UPDATE
    SET view_code  = EXCLUDED.view_code,
        view_name  = EXCLUDED.view_name,
        is_active  = EXCLUDED.is_active,
        synced_at  = now();

-- ---------------------------------------------------------------------------
-- 3. 法人主体（一个法人下的多个非法人机构，用于隔离演示）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.legal_entity
    (legal_entity_id, tenant_id, legal_name, tax_no, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('LE-DEMO-GROUP', 'T-DEMO', '示例集团（虚构）', NULL, TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (legal_entity_id) DO UPDATE
    SET legal_name = EXCLUDED.legal_name,
        is_active  = TRUE,
        updated_by = 'SEED',
        updated_at = now();

-- ---------------------------------------------------------------------------
-- 4. 组织节点（30 个：集团本部 6 + 电厂A 8 + 电厂B 8 + 新能源 8）
--    valid_from 统一为 2022-01-01（时点口径基线，见文首）；valid_to 保持 infinity。
--    改基线时只动 valid_from：valid_to 一旦不是 infinity，组织就会"到期消失"。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_unit
    (org_unit_id, tenant_id, org_code, org_name, org_nature, legal_entity_id,
     lifecycle_status, ext, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    -- 集团本部
    ('OU-GROUP',              'T-DEMO', 'OC-GROUP',              '示例集团本部',       'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-GROUP-FUEL',         'T-DEMO', 'OC-GROUP-FUEL',         '集团燃料部',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-GROUP-SAFETY',       'T-DEMO', 'OC-GROUP-SAFETY',       '集团安全监察部',     'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-GROUP-AUDIT',        'T-DEMO', 'OC-GROUP-AUDIT',        '集团审计部',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-GROUP-STRATEGY',     'T-DEMO', 'OC-GROUP-STRATEGY',     '集团战略部',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-GROUP-ADMIN',        'T-DEMO', 'OC-GROUP-ADMIN',        '集团综合管理部',     'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),

    -- 电厂A
    ('OU-PLANTA',             'T-DEMO', 'OC-PLANTA',             '电厂A',              'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTA-FUEL',        'T-DEMO', 'OC-PLANTA-FUEL',        '电厂A燃料部',        'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTA-FUEL-YARD',   'T-DEMO', 'OC-PLANTA-FUEL-YARD',   '电厂A燃料车间',      'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTA-OPS',         'T-DEMO', 'OC-PLANTA-OPS',         '电厂A运行部',        'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTA-OPS-SHIFT1',  'T-DEMO', 'OC-PLANTA-OPS-SHIFT1',  '电厂A运行一班',      'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTA-OPS-SHIFT2',  'T-DEMO', 'OC-PLANTA-OPS-SHIFT2',  '电厂A运行二班',      'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTA-MAINT',       'T-DEMO', 'OC-PLANTA-MAINT',       '电厂A检修部',        'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTA-MAINT-ELEC',  'T-DEMO', 'OC-PLANTA-MAINT-ELEC',  '电厂A电气检修班',    'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),

    -- 电厂B
    ('OU-PLANTB',             'T-DEMO', 'OC-PLANTB',             '电厂B',              'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTB-FUEL',        'T-DEMO', 'OC-PLANTB-FUEL',        '电厂B燃料部',        'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTB-FUEL-YARD',   'T-DEMO', 'OC-PLANTB-FUEL-YARD',   '电厂B燃料车间',      'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTB-OPS',         'T-DEMO', 'OC-PLANTB-OPS',         '电厂B运行部',        'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTB-OPS-SHIFT1',  'T-DEMO', 'OC-PLANTB-OPS-SHIFT1',  '电厂B运行一班',      'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTB-OPS-SHIFT2',  'T-DEMO', 'OC-PLANTB-OPS-SHIFT2',  '电厂B运行二班',      'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTB-MAINT',       'T-DEMO', 'OC-PLANTB-MAINT',       '电厂B检修部',        'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-PLANTB-MAINT-ELEC',  'T-DEMO', 'OC-PLANTB-MAINT-ELEC',  '电厂B电气检修班',    'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),

    -- 新能源公司
    ('OU-NEWENERGY',          'T-DEMO', 'OC-NEWENERGY',          '新能源公司',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-NE-OPS',             'T-DEMO', 'OC-NE-OPS',             '新能源生产运营部',   'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-NE-OPS-WIND',        'T-DEMO', 'OC-NE-OPS-WIND',        '风电运维班',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-NE-OPS-SOLAR',       'T-DEMO', 'OC-NE-OPS-SOLAR',       '光伏运维班',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-NE-DEV',             'T-DEMO', 'OC-NE-DEV',             '新能源项目开发部',   'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-NE-DEV-PROJ',        'T-DEMO', 'OC-NE-DEV-PROJ',        '项目开发组',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-NE-SAFETY',          'T-DEMO', 'OC-NE-SAFETY',          '新能源安全环保部',   'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('OU-NE-SAFETY-INSPECT',  'T-DEMO', 'OC-NE-SAFETY-INSPECT',  '安全检查组',         'EMPLOYMENT', 'LE-DEMO-GROUP', 'NORMAL', '{}'::jsonb, 'ACTIVE', 1, '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- 组织层级（递归生成 path；ltree label = 可读 ID 中的连字符替换为下划线）
WITH RECURSIVE edges(child_id, parent_id) AS (
    VALUES
        ('OU-GROUP',             NULL::varchar),
        ('OU-GROUP-FUEL',        'OU-GROUP'),
        ('OU-GROUP-SAFETY',      'OU-GROUP'),
        ('OU-GROUP-AUDIT',       'OU-GROUP'),
        ('OU-GROUP-STRATEGY',    'OU-GROUP'),
        ('OU-GROUP-ADMIN',       'OU-GROUP'),
        ('OU-PLANTA',            'OU-GROUP'),
        ('OU-PLANTA-FUEL',       'OU-PLANTA'),
        ('OU-PLANTA-FUEL-YARD',  'OU-PLANTA-FUEL'),
        ('OU-PLANTA-OPS',        'OU-PLANTA'),
        ('OU-PLANTA-OPS-SHIFT1', 'OU-PLANTA-OPS'),
        ('OU-PLANTA-OPS-SHIFT2', 'OU-PLANTA-OPS'),
        ('OU-PLANTA-MAINT',      'OU-PLANTA'),
        ('OU-PLANTA-MAINT-ELEC', 'OU-PLANTA-MAINT'),
        ('OU-PLANTB',            'OU-GROUP'),
        ('OU-PLANTB-FUEL',       'OU-PLANTB'),
        ('OU-PLANTB-FUEL-YARD',  'OU-PLANTB-FUEL'),
        ('OU-PLANTB-OPS',        'OU-PLANTB'),
        ('OU-PLANTB-OPS-SHIFT1', 'OU-PLANTB-OPS'),
        ('OU-PLANTB-OPS-SHIFT2', 'OU-PLANTB-OPS'),
        ('OU-PLANTB-MAINT',      'OU-PLANTB'),
        ('OU-PLANTB-MAINT-ELEC', 'OU-PLANTB-MAINT'),
        ('OU-NEWENERGY',         'OU-GROUP'),
        ('OU-NE-OPS',            'OU-NEWENERGY'),
        ('OU-NE-OPS-WIND',       'OU-NE-OPS'),
        ('OU-NE-OPS-SOLAR',      'OU-NE-OPS'),
        ('OU-NE-DEV',            'OU-NEWENERGY'),
        ('OU-NE-DEV-PROJ',       'OU-NE-DEV'),
        ('OU-NE-SAFETY',         'OU-NEWENERGY'),
        ('OU-NE-SAFETY-INSPECT', 'OU-NE-SAFETY')
),
tree AS (
    SELECT child_id, parent_id, 1 AS depth,
           translate(child_id, '-', '_')::ltree AS path
      FROM edges
     WHERE parent_id IS NULL
    UNION ALL
    SELECT e.child_id, e.parent_id, t.depth + 1,
           (t.path::text || '.' || translate(e.child_id, '-', '_'))::ltree
      FROM edges e
      JOIN tree t ON t.child_id = e.parent_id
)
INSERT INTO orgauth_org.org_hierarchy
    (hierarchy_id, tenant_id, view_id, parent_id, child_id, path, depth,
     record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
SELECT 'H-' || child_id, 'T-DEMO', 'V-ADMIN-DEMO', parent_id, child_id, path, depth,
       'ACTIVE', 1,
       '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity',
       'SEED', now(), 'SEED', now()
  FROM tree
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 4.5 岗位（8 个；ADR-019 v1.6）
--     position_id 用雪花形态的数字串（与写入侧守卫一致：只收数字 ID，不收编码/名称）。
--     其中新能源「生产运营部主任」故意没有任职，用于演示「空岗位 = 无岗位授权来源」。
--     job_family 只展示，不参与任何判定。
--     valid_from 与组织同基线 2022-01-01：岗位早于组织生效同样会造出
--     「2024 年有人在岗、岗位却还不存在」的口径矛盾。valid_to 保持 infinity。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.position
    (position_id, tenant_id, org_unit_id, position_code, position_name, job_family,
     is_active, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('910000000000000001', 'T-DEMO', 'OU-GROUP-FUEL',   'POS-GROUP-FUEL-DIR',     '集团燃料部-燃料部主任',   '管理序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('910000000000000002', 'T-DEMO', 'OU-PLANTA',       'POS-PLANTA-MANAGER',     '电厂A-厂长',             '管理序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('910000000000000003', 'T-DEMO', 'OU-PLANTA',       'POS-PLANTA-DEPUTY',      '电厂A-副厂长',           '管理序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('910000000000000004', 'T-DEMO', 'OU-PLANTA-FUEL',  'POS-PLANTA-FUEL-BUYER',  '电厂A燃料部-采购专员',    '专业序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('910000000000000005', 'T-DEMO', 'OU-GROUP-AUDIT',  'POS-GROUP-AUDIT-SPEC',   '集团审计部-审计专员',     '专业序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('910000000000000006', 'T-DEMO', 'OU-GROUP-SAFETY', 'POS-GROUP-SAFETY-LEAD',  '集团安全监察部-安全主管', '专业序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('910000000000000007', 'T-DEMO', 'OU-PLANTB',       'POS-PLANTB-MANAGER',     '电厂B-厂长',             '管理序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('910000000000000008', 'T-DEMO', 'OU-NE-OPS',       'POS-NE-OPS-DIR',         '新能源生产运营部主任',   '管理序列', TRUE, 'ACTIVE', 1,
     '2022-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 5. 隔离归属：集团本部留在 ROOT，三家电厂/公司整棵子树迁入各自单元
--    org_unit 插入时 V26 触发器先按父继承写了 ROOT，这里按业务边界纠正。
-- ---------------------------------------------------------------------------
UPDATE orgauth_org.org_isolation_membership
   SET isolation_unit_id = 'IU_PLANTA'
 WHERE tenant_id = 'T-DEMO'
   AND transaction_to = 'infinity'::timestamptz
   AND org_unit_id IN ('OU-PLANTA','OU-PLANTA-FUEL','OU-PLANTA-FUEL-YARD',
                       'OU-PLANTA-OPS','OU-PLANTA-OPS-SHIFT1','OU-PLANTA-OPS-SHIFT2',
                       'OU-PLANTA-MAINT','OU-PLANTA-MAINT-ELEC');

UPDATE orgauth_org.org_isolation_membership
   SET isolation_unit_id = 'IU_PLANTB'
 WHERE tenant_id = 'T-DEMO'
   AND transaction_to = 'infinity'::timestamptz
   AND org_unit_id IN ('OU-PLANTB','OU-PLANTB-FUEL','OU-PLANTB-FUEL-YARD',
                       'OU-PLANTB-OPS','OU-PLANTB-OPS-SHIFT1','OU-PLANTB-OPS-SHIFT2',
                       'OU-PLANTB-MAINT','OU-PLANTB-MAINT-ELEC');

UPDATE orgauth_org.org_isolation_membership
   SET isolation_unit_id = 'IU_NEWENERGY'
 WHERE tenant_id = 'T-DEMO'
   AND transaction_to = 'infinity'::timestamptz
   AND org_unit_id IN ('OU-NEWENERGY','OU-NE-OPS','OU-NE-OPS-WIND','OU-NE-OPS-SOLAR',
                       'OU-NE-DEV','OU-NE-DEV-PROJ','OU-NE-SAFETY','OU-NE-SAFETY-INSPECT');

-- 隔离归属快照（/check 唯一数据源；INSERT 触发器同步 isolation_unit_stat）
INSERT INTO orgauth_authz.authz_org_isolation_snapshot
    (tenant_id, org_unit_id, version_no, isolation_unit_id, isolation_path,
     record_status, valid_from, valid_to,
     transaction_from, transaction_to, source_message_id, synced_at)
SELECT m.tenant_id, m.org_unit_id, 1, m.isolation_unit_id, iu.path,
       'ACTIVE', m.valid_from, m.valid_to,
       now(), 'infinity'::timestamptz, NULL, now()
  FROM orgauth_org.org_isolation_membership m
  JOIN orgauth_org.isolation_unit iu
    ON iu.tenant_id = m.tenant_id
   AND iu.isolation_unit_id = m.isolation_unit_id
 WHERE m.tenant_id = 'T-DEMO'
   AND m.transaction_to = 'infinity'::timestamptz
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 6. 人员（14 人：13 名业务人员 + 演示管理员 P-DEMO-001）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('P-CHENGMIN',  'T-DEMO', 'PC-CHENGMIN',  'PERSON', '程敏', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ZHANGWEI',  'T-DEMO', 'PC-ZHANGWEI',  'PERSON', '张伟', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-WANGLEI',   'T-DEMO', 'PC-WANGLEI',   'PERSON', '王磊', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-QIANJIN',   'T-DEMO', 'PC-QIANJIN',   'PERSON', '钱进', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-SUNHAO',    'T-DEMO', 'PC-SUNHAO',    'PERSON', '孙浩', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-LIULI',     'T-DEMO', 'PC-LIULI',     'PERSON', '刘丽', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-ZHOUQ',     'T-DEMO', 'PC-ZHOUQ',     'PERSON', '周强', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-WUJING',    'T-DEMO', 'PC-WUJING',    'PERSON', '吴静', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-XULI',      'T-DEMO', 'PC-XULI',      'PERSON', '徐立', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-HANMEI',    'T-DEMO', 'PC-HANMEI',    'PERSON', '韩梅', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-GUOYANG',   'T-DEMO', 'PC-GUOYANG',   'PERSON', '郭阳', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-LINTAO',    'T-DEMO', 'PC-LINTAO',    'PERSON', '林涛', TRUE, 'SEED', now(), 'SEED', now()),
    ('P-DENGKE',    'T-DEMO', 'PC-DENGKE',    'PERSON', '邓可', TRUE, 'SEED', now(), 'SEED', now()),
    -- 演示管理员：本地管理员登录后的身份（必须始终有任职，否则系统进不去）
    ('P-DEMO-001',  'T-DEMO', 'PC-DEMO-001',  'PERSON', '演示管理员', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (party_id) DO UPDATE
    SET name = EXCLUDED.name, is_active = TRUE, updated_by = 'SEED', updated_at = now();

-- ---------------------------------------------------------------------------
-- 7. 任职（17 条；含一人多任职、调岗历史与演示管理员的主职）
--    P-ZHANGWEI：电厂A副厂长（主职）+ 集团燃料部经理（兼任，起始时间不同）
--    P-LIULI    ：集团审计部（2023-01 ~ 2025-05，已结束）
--                 → 集团战略部（2025-06 ~ 2026-03，历史调岗示例，已结束）
--                 → 电厂B检修部（2026-04 起，当前主职）；三段记录全部保留
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, position_id,
     org_nature, legal_entity_id, is_primary, assignment_type,
     record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ASG-CM-GROUP',        'T-DEMO', 'P-CHENGMIN',  'OU-GROUP',          NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ZW-GROUP-FUEL',   'T-DEMO', 'P-ZHANGWEI',  'OU-GROUP-FUEL',     '910000000000000001', 'EMPLOYMENT', 'LE-DEMO-GROUP', FALSE, 'CONCURRENT', 'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ZW-PLANTA-MANAGER','T-DEMO','P-ZHANGWEI', 'OU-PLANTA',         '910000000000000002', 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2025-03-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 王磊让出「电厂A-副厂长」：保留空岗位任职，作为「空岗位 = 无岗位授权来源」的现场样本
    ('ASG-WL-PLANTA',       'T-DEMO', 'P-WANGLEI',   'OU-PLANTA',         NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-06-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-QJ-PLANTB',       'T-DEMO', 'P-QIANJIN',   'OU-PLANTB',         '910000000000000007', 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-06-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-SH-NE',           'T-DEMO', 'P-SUNHAO',    'OU-NEWENERGY',      NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-06-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-LL-AUDIT-OLD',    'T-DEMO', 'P-LIULI',     'OU-GROUP-AUDIT',    '910000000000000005', 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2023-01-01T00:00:00Z', '2025-05-31T23:59:59Z', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-LL-STRATEGY',     'T-DEMO', 'P-LIULI',     'OU-GROUP-STRATEGY', NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2025-06-01T00:00:00Z', '2026-03-31T23:59:59Z', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-LL-PLANTB-MAINT', 'T-DEMO', 'P-LIULI',     'OU-PLANTB-MAINT',   NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2026-04-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-ZQ-PLANTA-FUEL',  'T-DEMO', 'P-ZHOUQ',     'OU-PLANTA-FUEL',    '910000000000000004', 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-08-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-WJ-PLANTB-OPS',   'T-DEMO', 'P-WUJING',    'OU-PLANTB-OPS',     NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-08-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-XL-NE-OPS',       'T-DEMO', 'P-XULI',      'OU-NE-OPS',         NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-08-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-HM-GROUP-SAFETY', 'T-DEMO', 'P-HANMEI',    'OU-GROUP-SAFETY',   '910000000000000006', 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-08-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-GY-GROUP-AUDIT',  'T-DEMO', 'P-GUOYANG',   'OU-GROUP-AUDIT',    '910000000000000005', 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-08-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ASG-LT-NE-DEV',       'T-DEMO', 'P-LINTAO',    'OU-NE-DEV',         NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-08-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 邓可：电厂A-副厂长（主职）。副厂长没有 PLANT_MANAGER，演示「岗位在、角色不在」→ DENY
    ('ASG-DK-PLANTA-DEPUTY','T-DEMO', 'P-DENGKE',   'OU-PLANTA',         '910000000000000003', 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-08-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 演示管理员主职：集团本部综合管理部（ROOT 隔离单元，全域角色的立足点）
    ('ASG-DEMO-ADMIN',      'T-DEMO', 'P-DEMO-001',  'OU-GROUP-ADMIN',    NULL, 'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE,  'PRIMARY',    'ACTIVE', 1, '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- 任职快照（/check 的唯一人员/组织来源）
INSERT INTO orgauth_authz.authz_assignment_snapshot
    (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
     assignment_type, org_nature, record_status,
     valid_from, valid_to, transaction_from, transaction_to,
     source_message_id, synced_at, legal_entity_id, position_id)
SELECT tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
       assignment_type, org_nature, record_status,
       valid_from, valid_to, transaction_from, transaction_to,
       NULL, now(), legal_entity_id, position_id
  FROM orgauth_assign.assignment
 WHERE tenant_id = 'T-DEMO'
ON CONFLICT DO NOTHING;

-- 组织路径快照（/check 的 ORG_TREE/COLLECTION 视图边界）
INSERT INTO orgauth_authz.authz_org_path_snapshot
    (tenant_id, hierarchy_id, version_no, view_id, parent_id, child_id,
     path, depth, record_status, valid_from, valid_to,
     transaction_from, transaction_to, source_message_id, synced_at)
SELECT tenant_id, hierarchy_id, version_no, view_id, parent_id, child_id,
       path, depth, record_status, valid_from, valid_to,
       transaction_from, transaction_to, NULL, now()
  FROM orgauth_org.org_hierarchy
 WHERE tenant_id = 'T-DEMO'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 8. 资源类型、权限（4 个角色共用）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list,
     is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('RT-ORG',     'T-DEMO', 'org',      '组织',     '["read","create","update","freeze","dissolve"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-ORDER',   'T-DEMO', 'order',    '订单',     '["read","create","update","delete"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-AUDIT',   'T-DEMO', 'audit',    '审计日志', '["read"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    -- 控制台页面自身的权限点：角色/权限页与账号绑定、禁止事项、集合管理需要 role:update
    ('RT-ROLE',    'T-DEMO', 'role',     '角色',     '["update"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    -- 组织变更（变更记录页「新建变更」/「执行」按钮）
    ('RT-CHANGE',  'T-DEMO', 'change',   '组织变更', '["create","execute"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    -- 资源目录（「+ 新建资源」按钮）
    ('RT-RESOURCE','T-DEMO', 'resource', '资源目录', '["register"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, resource_code) DO UPDATE
    SET resource_name = EXCLUDED.resource_name,
        action_list   = EXCLUDED.action_list,
        is_active     = TRUE,
        updated_by    = 'SEED',
        updated_at    = now();

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name,
     is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('PM-ORG-READ',     'T-DEMO', 'RT-ORG',   'org:read',     '组织-查询', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-CREATE',   'T-DEMO', 'RT-ORG',   'org:create',   '组织-新建', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-UPDATE',   'T-DEMO', 'RT-ORG',   'org:update',   '组织-修改', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-FREEZE',   'T-DEMO', 'RT-ORG',   'org:freeze',   '组织-冻结', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-DISSOLVE', 'T-DEMO', 'RT-ORG',   'org:dissolve', '组织-撤销', TRUE, 'SEED', now(), 'SEED', now()),
    -- 组织变更：create=新建变更，execute=执行变更（前端「+ 新建变更」「执行」按钮）
    ('PM-CHANGE-CREATE',  'T-DEMO', 'RT-CHANGE',  'change:create',  '组织变更-新建', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-CHANGE-EXECUTE', 'T-DEMO', 'RT-CHANGE',  'change:execute', '组织变更-执行', TRUE, 'SEED', now(), 'SEED', now()),
    -- 资源目录：register=在线注册资源类型（前端「+ 新建资源」按钮）
    ('PM-RES-REGISTER',   'T-DEMO', 'RT-RESOURCE','resource:register', '资源目录-注册', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORDER-READ',   'T-DEMO', 'RT-ORDER', 'order:read',   '订单-查询', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORDER-CREATE', 'T-DEMO', 'RT-ORDER', 'order:create', '订单-新建', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORDER-UPDATE', 'T-DEMO', 'RT-ORDER', 'order:update', '订单-修改', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORDER-DELETE', 'T-DEMO', 'RT-ORDER', 'order:delete', '订单-删除', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ROLE-UPDATE',  'T-DEMO', 'RT-ROLE',  'role:update',  '角色-修改', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-AUDIT-READ',   'T-DEMO', 'RT-AUDIT', 'audit:read',   '审计日志-查看', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, permission_code) DO UPDATE
    SET permission_name = EXCLUDED.permission_name,
        is_active       = TRUE,
        updated_by      = 'SEED',
        updated_at      = now();

-- ---------------------------------------------------------------------------
-- 9. 五个角色
--    GROUP_ADMIN 全范围；PLANT_MANAGER 本单位子树；
--    SECTOR_LEAD 火电板块集合；AUDITOR 只读 + 可查历史；
--    DEPT_MANAGER 部门子树（第二类「岗位授权」样本，证明不是厂长专属）。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ROLE-GROUP-ADMIN',    'T-DEMO', 'GROUP_ADMIN',    '集团管理员', 'GLOBAL', TRUE, 'SEED', now(), 'SEED', now()),
    ('ROLE-PLANT-MANAGER',  'T-DEMO', 'PLANT_MANAGER',  '厂长',       'ORG',    TRUE, 'SEED', now(), 'SEED', now()),
    ('ROLE-SECTOR-LEAD',    'T-DEMO', 'SECTOR_LEAD',    '板块负责人', 'ORG',    TRUE, 'SEED', now(), 'SEED', now()),
    ('ROLE-AUDITOR',        'T-DEMO', 'AUDITOR',        '审计员',     'ORG',    TRUE, 'SEED', now(), 'SEED', now()),
    ('ROLE-DEPT-MANAGER',   'T-DEMO', 'DEPT_MANAGER',   '部门经理',   'ORG',    TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, role_code) DO UPDATE
    SET role_name = EXCLUDED.role_name,
        is_active = TRUE,
        updated_by = 'SEED',
        updated_at = now();

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    -- GROUP_ADMIN：组织/订单/审计的完整读写
    ('RP-GA-ORG-READ',     'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORG-READ',     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORG-CREATE',   'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORG-CREATE',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORG-UPDATE',   'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORG-UPDATE',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORDER-READ',   'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORDER-READ',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORDER-CREATE', 'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORDER-CREATE', 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORDER-UPDATE', 'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORDER-UPDATE', 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORDER-DELETE', 'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ORDER-DELETE', 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-AUDIT-READ',   'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-AUDIT-READ',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 控制台角色/权限页需要 role:update（前端路由 meta.permission）
    ('RP-GA-ROLE-UPDATE',  'T-DEMO', 'ROLE-GROUP-ADMIN',   'PM-ROLE-UPDATE',  'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 集团管理员：组织冻结/撤销、组织变更新建/执行、资源注册（控制台按钮的权限码来源）
    ('RP-GA-ORG-FREEZE',    'T-DEMO', 'ROLE-GROUP-ADMIN', 'PM-ORG-FREEZE',    'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-ORG-DISSOLVE',  'T-DEMO', 'ROLE-GROUP-ADMIN', 'PM-ORG-DISSOLVE',  'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-CHANGE-CREATE', 'T-DEMO', 'ROLE-GROUP-ADMIN', 'PM-CHANGE-CREATE', 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-CHANGE-EXECUTE','T-DEMO', 'ROLE-GROUP-ADMIN', 'PM-CHANGE-EXECUTE','ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-GA-RES-REGISTER',  'T-DEMO', 'ROLE-GROUP-ADMIN', 'PM-RES-REGISTER',  'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- PLANT_MANAGER：本厂可用——只能新建变更、冻结本厂组织，不能撤销组织、不能执行变更
    ('RP-PM-CHANGE-CREATE','T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-CHANGE-CREATE','ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-PM-ORG-FREEZE',   'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-ORG-FREEZE',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- PLANT_MANAGER：本单位组织查询 + 订单读写
    ('RP-PM-ORG-READ',     'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-ORG-READ',     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-PM-ORDER-READ',   'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-ORDER-READ',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-PM-ORDER-UPDATE', 'T-DEMO', 'ROLE-PLANT-MANAGER', 'PM-ORDER-UPDATE', 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- SECTOR_LEAD：板块内组织/订单只读
    ('RP-SL-ORG-READ',     'T-DEMO', 'ROLE-SECTOR-LEAD',   'PM-ORG-READ',     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-SL-ORDER-READ',   'T-DEMO', 'ROLE-SECTOR-LEAD',   'PM-ORDER-READ',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- AUDITOR：只读（组织/订单/审计），不授 order:delete
    ('RP-AU-ORG-READ',     'T-DEMO', 'ROLE-AUDITOR',       'PM-ORG-READ',     'ACTIVE', 1, '2023-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-AU-ORDER-READ',   'T-DEMO', 'ROLE-AUDITOR',       'PM-ORDER-READ',   'ACTIVE', 1, '2023-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-AU-AUDIT-READ',   'T-DEMO', 'ROLE-AUDITOR',       'PM-AUDIT-READ',   'ACTIVE', 1, '2023-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- DEPT_MANAGER：本部门组织查询 + 订单查询 + 新建变更
    ('RP-DM-ORG-READ',     'T-DEMO', 'ROLE-DEPT-MANAGER',  'PM-ORG-READ',     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-DM-ORDER-READ',   'T-DEMO', 'ROLE-DEPT-MANAGER',  'PM-ORDER-READ',   'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-DM-CHANGE-CREATE','T-DEMO', 'ROLE-DEPT-MANAGER',  'PM-CHANGE-CREATE','ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 10. 范围策略（4 条）与角色绑定
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value,
     view_id, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('SP-GROUP-ALL',      'T-DEMO', '集团全范围',       'ALL',
     '{}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SEED', now(), 'SEED', now()),
    ('SP-PLANT-A-TREE',   'T-DEMO', '电厂A整棵子树',    'ORG_TREE',
     '{"org_unit_id":"OU-PLANTA"}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SEED', now(), 'SEED', now()),
    ('SP-SECTOR-FIRE',    'T-DEMO', '火电板块集合',     'COLLECTION',
     '{"collection_id":"COL-FIRE"}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SEED', now(), 'SEED', now()),
    ('SP-AUDITOR-ALL',    'T-DEMO', '审计全范围只读',   'ALL',
     '{}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SEED', now(), 'SEED', now()),
    ('SP-SAFETY-TREE',    'T-DEMO', '集团安全监察部子树', 'ORG_TREE',
     '{"org_unit_id":"OU-GROUP-SAFETY"}'::jsonb, 'V-ADMIN-DEMO', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (policy_id) DO UPDATE
    SET policy_name       = EXCLUDED.policy_name,
        scope_rule_type   = EXCLUDED.scope_rule_type,
        scope_rule_value  = EXCLUDED.scope_rule_value,
        view_id           = EXCLUDED.view_id,
        is_active         = TRUE,
        updated_by        = 'SEED',
        updated_at        = now();

INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RSP-GA-ALL',     'T-DEMO', 'ROLE-GROUP-ADMIN',   'SP-GROUP-ALL',    NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RSP-PM-TREE',    'T-DEMO', 'ROLE-PLANT-MANAGER', 'SP-PLANT-A-TREE', NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RSP-SL-FIRE',    'T-DEMO', 'ROLE-SECTOR-LEAD',   'SP-SECTOR-FIRE',  NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RSP-AU-ALL',     'T-DEMO', 'ROLE-AUDITOR',       'SP-AUDITOR-ALL',  NULL, 'ACTIVE', 1, '2023-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RSP-DM-SAFETY',  'T-DEMO', 'ROLE-DEPT-MANAGER',  'SP-SAFETY-TREE',  NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 11. 角色分配（9 条；3 条 carrier_type=POSITION；1 条带时间窗）
--     关键定稿：PLANT_MANAGER 只配在「电厂A-厂长」岗位上，不配给张伟个人。
--       → 张伟在岗时 ALLOW（Sources:POSITION）；调岗后自动 DENY；
--         邓可接任厂长后自动 ALLOW，全程不需要重新配授权。
--     第二类岗位样本：DEPT_MANAGER 配在「集团安全监察部-安全主管」岗位上。
--     时间窗挂在 DEPT_MANAGER 岗位授权上（工作日 08:00–18:00），不拖累厂长演示。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
     time_window,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RA-CM-GROUP', 'T-DEMO', 'ROLE-GROUP-ADMIN', 'ASSIGNMENT', 'ASG-CM-GROUP',
     NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 演示管理员：集团综合管理部主任职上授 GROUP_ADMIN（GLOBAL + 全域 ALL 策略）
    ('RA-DEMO-ADMIN', 'T-DEMO', 'ROLE-GROUP-ADMIN', 'ASSIGNMENT', 'ASG-DEMO-ADMIN',
     NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- ★ 岗位授权主样本：厂长角色 → 电厂A-厂长岗位（换人不用重配）
    ('RA-POS-PLANT-MANAGER', 'T-DEMO', 'ROLE-PLANT-MANAGER', 'POSITION', '910000000000000002',
     NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 第二类岗位授权样本：部门经理角色 → 集团安全监察部-安全主管岗位（带时间窗）
    ('RA-POS-DEPT-MANAGER', 'T-DEMO', 'ROLE-DEPT-MANAGER', 'POSITION', '910000000000000006',
     '{"tz":"Asia/Shanghai","windows":[{"days":["MON","TUE","WED","THU","FRI"],"from":"08:00","to":"18:00"}]}'::jsonb,
     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 张伟的板块负责人直配挂在「兼任」任职上；/check 只读当前 acting_assignment，
    -- 所以不会把这条带到厂长任职上（多任职取并集是契约明令禁止的）。
    ('RA-ZW-SECTOR', 'T-DEMO', 'ROLE-SECTOR-LEAD', 'ASSIGNMENT', 'ASG-ZW-GROUP-FUEL',
     NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RA-LL-AUDIT-OLD', 'T-DEMO', 'ROLE-AUDITOR', 'ASSIGNMENT', 'ASG-LL-AUDIT-OLD',
     NULL, 'ACTIVE', 1, '2023-01-01T00:00:00Z', '2025-05-31T23:59:59Z', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 2025-06 历史调岗：审计部 → 战略部，角色分配随新任职另起一段（旧段保留）
    ('RA-LL-STRATEGY', 'T-DEMO', 'ROLE-AUDITOR', 'ASSIGNMENT', 'ASG-LL-STRATEGY',
     NULL, 'ACTIVE', 1, '2025-06-01T00:00:00Z', '2026-03-31T23:59:59Z', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RA-LL-AUDIT-NEW', 'T-DEMO', 'ROLE-AUDITOR', 'ASSIGNMENT', 'ASG-LL-PLANTB-MAINT',
     NULL, 'ACTIVE', 1, '2026-04-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- ADR-019 演示：把 AUDITOR 配到「集团审计部-审计专员」岗位上（carrier_type=POSITION）。
    -- 郭阳在该岗位、没有任何 AUDITOR 直配，登录后仍应自动获得审计员权限。
    ('RA-POS-AUDITOR', 'T-DEMO', 'ROLE-AUDITOR', 'POSITION', '910000000000000005',
     NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 12. 隔离穿透授权（只用于演示"全范围/板块负责人/审计员跨单元可见"）
--     方向严格 ROOT → 子单元，带理由与批准人（V25 R2）。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.isolation_penetration_grant
    (grant_id, tenant_id, subject_type, subject_id,
     from_isolation_unit_id, target_isolation_unit_id, target_path,
     resource_type, reason, approved_by,
     valid_from, valid_to, is_active,
     created_by, created_at, updated_by, updated_at)
SELECT v.grant_id, 'T-DEMO', 'PARTY', v.subject_id,
       r.isolation_unit_id, iu.isolation_unit_id, iu.path,
       NULL, v.reason, v.approved_by,
       '2026-01-01T00:00:00Z', 'infinity', TRUE,
       'SEED', now(), 'SEED', now()
  FROM (VALUES
        ('IPG-CM-PLANTA',    'P-CHENGMIN', 'IU_PLANTA',    '集团管理员跨电厂A巡检',       'P-GUOYANG'),
        ('IPG-CM-PLANTB',    'P-CHENGMIN', 'IU_PLANTB',    '集团管理员跨电厂B巡检',       'P-GUOYANG'),
        ('IPG-CM-NE',        'P-CHENGMIN', 'IU_NEWENERGY', '集团管理员跨新能源公司巡检',   'P-GUOYANG'),
        ('IPG-LL-PLANTA',    'P-LIULI',    'IU_PLANTA',    '审计员跨电厂A审计',           'P-GUOYANG'),
        ('IPG-LL-PLANTB',    'P-LIULI',    'IU_PLANTB',    '审计员跨电厂B审计',           'P-GUOYANG'),
        ('IPG-LL-NE',        'P-LIULI',    'IU_NEWENERGY', '审计员跨新能源公司审计',       'P-GUOYANG'),
        -- 演示管理员全域可见：ROOT → 三个子单元的显式穿透（与集团管理员口径一致）
        ('IPG-DEMO-PLANTA',  'P-DEMO-001', 'IU_PLANTA',    '演示管理员跨电厂A全域巡检',   'P-CHENGMIN'),
        ('IPG-DEMO-PLANTB',  'P-DEMO-001', 'IU_PLANTB',    '演示管理员跨电厂B全域巡检',   'P-CHENGMIN'),
        ('IPG-DEMO-NE',      'P-DEMO-001', 'IU_NEWENERGY', '演示管理员跨新能源公司巡检',   'P-CHENGMIN')
       ) AS v(grant_id, subject_id, target_unit, reason, approved_by)
  JOIN orgauth_org.isolation_unit iu
    ON iu.tenant_id = 'T-DEMO' AND iu.isolation_unit_id = v.target_unit
  CROSS JOIN (SELECT isolation_unit_id FROM orgauth_org.isolation_unit
               WHERE tenant_id = 'T-DEMO' AND is_root) r
ON CONFLICT (grant_id) DO UPDATE
    SET reason      = EXCLUDED.reason,
        approved_by = EXCLUDED.approved_by,
        target_path = EXCLUDED.target_path,
        is_active   = TRUE,
        updated_by  = 'SEED',
        updated_at  = now();

-- ---------------------------------------------------------------------------
-- 13. 集合：火电板块 / 安全生产委员会
--     这里用显式成员（跨 2 家电厂 + 集团本部若干部门），随后写版本 1 快照。
--     成员快照不可变：重跑只 ON CONFLICT DO NOTHING，不删旧版本。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_collection
    (collection_id, tenant_id, collection_code, collection_name,
     current_version, member_count, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('COL-FIRE',   'T-DEMO', 'FIRE_POWER',       '火电板块',       1, 0, TRUE, 'SEED', now(), 'SEED', now()),
    ('COL-SAFETY', 'T-DEMO', 'SAFETY_COMMITTEE', '安全生产委员会', 1, 0, TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (collection_id) DO UPDATE
    SET collection_code = EXCLUDED.collection_code,
        collection_name = EXCLUDED.collection_name,
        current_version = 1,
        member_count    = 0,
        is_active       = TRUE,
        updated_by      = 'SEED',
        updated_at      = now();

INSERT INTO orgauth_authz.authz_collection_member
    (member_id, tenant_id, collection_id, org_unit_id,
     version_no, record_status, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    -- 火电板块：2 家电厂 + 集团本部 3 个部门 + 2 家电厂燃料部
    ('ACM-FIRE-01', 'T-DEMO', 'COL-FIRE', 'OU-PLANTA',        1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-FIRE-02', 'T-DEMO', 'COL-FIRE', 'OU-PLANTB',        1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-FIRE-03', 'T-DEMO', 'COL-FIRE', 'OU-GROUP-FUEL',    1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-FIRE-04', 'T-DEMO', 'COL-FIRE', 'OU-GROUP-SAFETY',  1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-FIRE-05', 'T-DEMO', 'COL-FIRE', 'OU-GROUP-STRATEGY',1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-FIRE-06', 'T-DEMO', 'COL-FIRE', 'OU-PLANTA-FUEL',   1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-FIRE-07', 'T-DEMO', 'COL-FIRE', 'OU-PLANTB-FUEL',   1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    -- 安全生产委员会：委员所在部门（跨 3 家二级单位 + 集团本部）
    ('ACM-SAFETY-01','T-DEMO', 'COL-SAFETY', 'OU-GROUP-SAFETY',  1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-SAFETY-02','T-DEMO', 'COL-SAFETY', 'OU-PLANTA-OPS',    1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-SAFETY-03','T-DEMO', 'COL-SAFETY', 'OU-PLANTB-OPS',    1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-SAFETY-04','T-DEMO', 'COL-SAFETY', 'OU-NE-SAFETY',     1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('ACM-SAFETY-05','T-DEMO', 'COL-SAFETY', 'OU-NE-OPS',        1, 'ACTIVE', '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- 版本 1 成员快照：显式成员 + 当前隔离单元冗余（判定只读快照与计数）
INSERT INTO orgauth_authz.authz_collection_member_snapshot
    (tenant_id, collection_id, collection_version, org_unit_id,
     source_kind, rule_id, isolation_unit_id,
     valid_from, valid_to, built_at, source_message_id)
SELECT m.tenant_id, m.collection_id, 1, m.org_unit_id,
       'EXPLICIT', NULL, iso.isolation_unit_id,
       '2026-01-01T00:00:00Z', 'infinity', now(), NULL
  FROM orgauth_authz.authz_collection_member m
  JOIN orgauth_authz.authz_org_isolation_snapshot iso
    ON iso.tenant_id = m.tenant_id
   AND iso.org_unit_id = m.org_unit_id
   AND iso.transaction_to = 'infinity'::timestamptz
 WHERE m.tenant_id = 'T-DEMO'
   AND m.transaction_to = 'infinity'::timestamptz
ON CONFLICT DO NOTHING;

-- 成员数以快照为准（快照不可变，本脚本版本号固定为 1）
UPDATE orgauth_authz.authz_collection c
   SET member_count = (
        SELECT count(*)::int
          FROM orgauth_authz.authz_collection_member_snapshot s
         WHERE s.tenant_id = c.tenant_id
           AND s.collection_id = c.collection_id
           AND s.collection_version = c.current_version)
 WHERE c.tenant_id = 'T-DEMO'
   AND c.collection_id IN ('COL-FIRE', 'COL-SAFETY');

-- 判定预聚合：按隔离单元、按视图×隔离单元
INSERT INTO orgauth_authz.collection_unit_count
    (tenant_id, collection_id, collection_version, isolation_unit_id, member_count)
SELECT s.tenant_id, s.collection_id, s.collection_version,
       s.isolation_unit_id, count(*)::int
  FROM orgauth_authz.authz_collection_member_snapshot s
  JOIN orgauth_authz.authz_collection c
    ON c.tenant_id = s.tenant_id
   AND c.collection_id = s.collection_id
   AND c.current_version = s.collection_version
 WHERE s.tenant_id = 'T-DEMO'
 GROUP BY s.tenant_id, s.collection_id, s.collection_version, s.isolation_unit_id
ON CONFLICT (tenant_id, collection_id, collection_version, isolation_unit_id)
DO UPDATE SET member_count = EXCLUDED.member_count;

INSERT INTO orgauth_authz.collection_view_unit_count
    (tenant_id, collection_id, collection_version, view_id, isolation_unit_id, member_count)
SELECT s.tenant_id, s.collection_id, s.collection_version,
       h.view_id, s.isolation_unit_id, count(*)::int
  FROM orgauth_authz.authz_collection_member_snapshot s
  JOIN orgauth_authz.authz_collection c
    ON c.tenant_id = s.tenant_id
   AND c.collection_id = s.collection_id
   AND c.current_version = s.collection_version
  JOIN (
        SELECT DISTINCT tenant_id, view_id, child_id
          FROM orgauth_authz.authz_org_path_snapshot
         WHERE tenant_id = 'T-DEMO'
           AND transaction_to = 'infinity'::timestamptz
       ) h
    ON h.tenant_id = s.tenant_id
   AND h.child_id = s.org_unit_id
 WHERE s.tenant_id = 'T-DEMO'
 GROUP BY s.tenant_id, s.collection_id, s.collection_version, h.view_id, s.isolation_unit_id
ON CONFLICT (tenant_id, collection_id, collection_version, view_id, isolation_unit_id)
DO UPDATE SET member_count = EXCLUDED.member_count;

-- ---------------------------------------------------------------------------
-- 14. 事务内自检（行数/不变量不对就整单回滚）
-- ---------------------------------------------------------------------------
DO $do$
DECLARE
    v_orgs        int;
    v_parties     int;
    v_assignments int;
    v_roles       int;
    v_members_ok  int;
    v_missing     int;
    v_multi       int;
    v_units       int;
    v_timewin     int;
    v_positions   int;
    v_pos_assign  int;
    v_pos_empty   int;
    v_pos_grants  int;
    v_zw_mgr      int;
    v_zw_grant    int;
    v_dk_deputy   int;
    v_dk_grant    int;
    v_dept_grant  int;
    v_orgread     int;
    -- 时点口径自检（2026-11-19 修复）：任职不得早于其组织；2021/2024 两个时点必须自洽
    v_asg_before_org int;
    v_pos_before_org int;
    v_bad_asg     text;
    v_t2021       timestamptz := '2021-01-01T00:00:00Z';
    v_t2024       timestamptz := '2024-06-01T00:00:00Z';
    v_orgs_2021   int;
    v_pos_2021    int;
    v_people_2021 int;
    v_orgs_2024   int;
    v_pos_2024    int;
    v_people_2024 int;
BEGIN
    SELECT count(*) INTO v_orgs FROM orgauth_org.org_unit
     WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity';
    SELECT count(*) INTO v_parties FROM orgauth_core.party WHERE tenant_id = 'T-DEMO';
    SELECT count(*) INTO v_assignments FROM orgauth_assign.assignment
     WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity';
    SELECT count(*) INTO v_roles FROM orgauth_authz.role WHERE tenant_id = 'T-DEMO';
    SELECT count(*) INTO v_units FROM orgauth_org.isolation_unit
     WHERE tenant_id = 'T-DEMO' AND is_active;
    SELECT count(*) INTO v_timewin FROM orgauth_authz.role_assignment
     WHERE tenant_id = 'T-DEMO' AND time_window IS NOT NULL;
    -- ADR-019：岗位数 / 已落岗位的任职数 / 空岗位任职数 / POSITION 授权数
    SELECT count(*) INTO v_positions FROM orgauth_org.position
     WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'::timestamptz;
    SELECT count(*) INTO v_pos_assign FROM orgauth_assign.assignment
     WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'::timestamptz
       AND position_id IS NOT NULL;
    SELECT count(*) INTO v_pos_empty FROM orgauth_assign.assignment
     WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'::timestamptz
       AND position_id IS NULL;
    SELECT count(*) INTO v_pos_grants FROM orgauth_authz.role_assignment
     WHERE tenant_id = 'T-DEMO' AND carrier_type = 'POSITION'
       AND transaction_to = 'infinity'::timestamptz;

    IF v_orgs <> 30 THEN
        RAISE EXCEPTION '自检失败：组织节点期望 30，实际 %', v_orgs;
    END IF;
    IF v_parties <> 14 THEN
        RAISE EXCEPTION '自检失败：人员期望 14（含 P-DEMO-001），实际 %', v_parties;
    END IF;
    IF v_assignments <> 17 THEN
        RAISE EXCEPTION '自检失败：任职期望 17（含演示管理员与刘丽两段历史调岗），实际 %', v_assignments;
    END IF;
    IF v_roles <> 5 THEN
        RAISE EXCEPTION '自检失败：角色期望 5（含 DEPT_MANAGER），实际 %', v_roles;
    END IF;
    IF v_units <> 4 THEN
        RAISE EXCEPTION '自检失败：隔离单元期望 4（ROOT+3），实际 %', v_units;
    END IF;
    IF v_timewin <> 1 THEN
        RAISE EXCEPTION '自检失败：带时间窗的授权期望 1，实际 %', v_timewin;
    END IF;
    -- ADR-019：模板必须带岗位数据，且必须保留“空岗位”样本（否则没法演示零隐式继承）
    IF v_positions <> 8 THEN
        RAISE EXCEPTION '自检失败：岗位期望 8，实际 %', v_positions;
    END IF;
    IF v_pos_assign <> 8 THEN
        RAISE EXCEPTION '自检失败：已落 position_id 的任职期望 8，实际 %', v_pos_assign;
    END IF;
    IF v_pos_empty <> 9 THEN
        RAISE EXCEPTION '自检失败：空岗位任职期望 9，实际 %', v_pos_empty;
    END IF;
    IF v_pos_grants <> 3 THEN
        RAISE EXCEPTION '自检失败：POSITION 角色授权期望 3（厂长/部门经理/审计员），实际 %', v_pos_grants;
    END IF;

    -- ★ 演示定稿态断言（失败即整单回滚；防止模板再次被“测试残留”污染）
    -- 1) 张伟主职 = 电厂A-厂长，且岗位启用、组织一致
    SELECT count(*) INTO v_zw_mgr
      FROM orgauth_assign.assignment a
      JOIN orgauth_org.position p
        ON p.tenant_id = a.tenant_id
       AND p.position_id = a.position_id
       AND p.transaction_to = 'infinity'::timestamptz
     WHERE a.tenant_id = 'T-DEMO'
       AND a.party_id = 'P-ZHANGWEI'
       AND a.is_primary
       AND a.transaction_to = 'infinity'::timestamptz
       AND a.valid_from <= now() AND a.valid_to > now()
       AND a.org_unit_id = 'OU-PLANTA'
       AND p.position_code = 'POS-PLANTA-MANAGER'
       AND p.is_active;
    IF v_zw_mgr <> 1 THEN
        RAISE EXCEPTION '自检失败：张伟主职必须是 电厂A-厂长（POS-PLANTA-MANAGER @ OU-PLANTA），实际命中 %', v_zw_mgr;
    END IF;

    -- 2) PLANT_MANAGER 必须挂在「电厂A-厂长」这个岗位上（carrier_type=POSITION）
    SELECT count(*) INTO v_zw_grant
      FROM orgauth_authz.role_assignment ra
      JOIN orgauth_authz.role r
        ON r.tenant_id = ra.tenant_id AND r.role_id = ra.role_id
      JOIN orgauth_org.position p
        ON p.tenant_id = ra.tenant_id
       AND p.position_id = ra.carrier_id
       AND p.transaction_to = 'infinity'::timestamptz
     WHERE ra.tenant_id = 'T-DEMO'
       AND ra.carrier_type = 'POSITION'
       AND ra.transaction_to = 'infinity'::timestamptz
       AND ra.valid_from <= now() AND ra.valid_to > now()
       AND r.role_code = 'PLANT_MANAGER'
       AND p.position_code = 'POS-PLANTA-MANAGER';
    IF v_zw_grant <> 1 THEN
        RAISE EXCEPTION '自检失败：PLANT_MANAGER 未唯一授予「电厂A-厂长」岗位（实际 % 行）', v_zw_grant;
    END IF;

    -- 3) 张伟 org:read 电厂A 的授权链必须完整：岗位→角色→权限→ORG_TREE(OU-PLANTA)
    SELECT count(*) INTO v_orgread
      FROM orgauth_authz.role_assignment ra
      JOIN orgauth_authz.role r
        ON r.tenant_id = ra.tenant_id AND r.role_id = ra.role_id AND r.is_active
      JOIN orgauth_authz.role_permission rp
        ON rp.tenant_id = r.tenant_id AND rp.role_id = r.role_id
       AND rp.transaction_to = 'infinity'::timestamptz
       AND rp.valid_from <= now() AND rp.valid_to > now()
      JOIN orgauth_authz.permission pm
        ON pm.tenant_id = rp.tenant_id AND pm.permission_id = rp.permission_id AND pm.is_active
      JOIN orgauth_authz.role_scope_policy rsp
        ON rsp.tenant_id = r.tenant_id AND rsp.role_id = r.role_id
       AND rsp.transaction_to = 'infinity'::timestamptz
       AND rsp.valid_from <= now() AND rsp.valid_to > now()
      JOIN orgauth_authz.scope_policy sp
        ON sp.tenant_id = rsp.tenant_id AND sp.policy_id = rsp.policy_id AND sp.is_active
      JOIN orgauth_org.position p
        ON p.tenant_id = ra.tenant_id AND p.position_id = ra.carrier_id
       AND p.transaction_to = 'infinity'::timestamptz
     WHERE ra.tenant_id = 'T-DEMO'
       AND ra.carrier_type = 'POSITION'
       AND ra.transaction_to = 'infinity'::timestamptz
       AND r.role_code = 'PLANT_MANAGER'
       AND pm.permission_code = 'org:read'
       AND sp.scope_rule_type = 'ORG_TREE'
       AND (sp.scope_rule_value ->> 'org_unit_id') = 'OU-PLANTA'
       AND p.position_code = 'POS-PLANTA-MANAGER';
    IF v_orgread < 1 THEN
        RAISE EXCEPTION '自检失败：岗位 PLANT_MANAGER 的 org:read 授权链不完整（岗位→角色→权限→ORG_TREE 电厂A）';
    END IF;

    -- 4) 邓可主职 = 电厂A-副厂长，且不得有任何 PLANT_MANAGER 来源（保证副厂长 DENY）
    SELECT count(*) INTO v_dk_deputy
      FROM orgauth_assign.assignment a
      JOIN orgauth_org.position p
        ON p.tenant_id = a.tenant_id
       AND p.position_id = a.position_id
       AND p.transaction_to = 'infinity'::timestamptz
     WHERE a.tenant_id = 'T-DEMO'
       AND a.party_id = 'P-DENGKE'
       AND a.is_primary
       AND a.transaction_to = 'infinity'::timestamptz
       AND a.org_unit_id = 'OU-PLANTA'
       AND p.position_code = 'POS-PLANTA-DEPUTY';
    IF v_dk_deputy <> 1 THEN
        RAISE EXCEPTION '自检失败：邓可主职必须是 电厂A-副厂长（POS-PLANTA-DEPUTY @ OU-PLANTA），实际命中 %', v_dk_deputy;
    END IF;

    SELECT count(*) INTO v_dk_grant
      FROM orgauth_authz.role_assignment ra
      JOIN orgauth_authz.role r
        ON r.tenant_id = ra.tenant_id AND r.role_id = ra.role_id
     WHERE ra.tenant_id = 'T-DEMO'
       AND ra.transaction_to = 'infinity'::timestamptz
       AND r.role_code = 'PLANT_MANAGER'
       AND ((ra.carrier_type = 'POSITION' AND ra.carrier_id = '910000000000000003')
         OR (ra.carrier_type = 'ASSIGNMENT'
             AND ra.carrier_id IN (SELECT assignment_id FROM orgauth_assign.assignment
                                    WHERE tenant_id = 'T-DEMO' AND party_id = 'P-DENGKE'
                                      AND transaction_to = 'infinity'::timestamptz)));
    IF v_dk_grant <> 0 THEN
        RAISE EXCEPTION '自检失败：邓可（副厂长）不应有 PLANT_MANAGER 来源，实际 % 行', v_dk_grant;
    END IF;

    -- 5) 第二类岗位授权样本：DEPT_MANAGER 配在「集团安全监察部-安全主管」岗位
    SELECT count(*) INTO v_dept_grant
      FROM orgauth_authz.role_assignment ra
      JOIN orgauth_authz.role r
        ON r.tenant_id = ra.tenant_id AND r.role_id = ra.role_id
      JOIN orgauth_org.position p
        ON p.tenant_id = ra.tenant_id AND p.position_id = ra.carrier_id
       AND p.transaction_to = 'infinity'::timestamptz
     WHERE ra.tenant_id = 'T-DEMO'
       AND ra.carrier_type = 'POSITION'
       AND ra.transaction_to = 'infinity'::timestamptz
       AND r.role_code = 'DEPT_MANAGER'
       AND p.position_code = 'POS-GROUP-SAFETY-LEAD';
    IF v_dept_grant <> 1 THEN
        RAISE EXCEPTION '自检失败：DEPT_MANAGER 未唯一授予「集团安全监察部-安全主管」岗位（实际 % 行）', v_dept_grant;
    END IF;
    -- 已落岗位的每一条任职，其岗位必须存在、启用、且与任职组织一致（写入侧守卫的数据版）
    SELECT count(*) INTO v_missing
      FROM orgauth_assign.assignment a
     WHERE a.tenant_id = 'T-DEMO'
       AND a.transaction_to = 'infinity'::timestamptz
       AND a.position_id IS NOT NULL
       AND NOT EXISTS (
           SELECT 1 FROM orgauth_org.position p
            WHERE p.tenant_id = a.tenant_id
              AND p.position_id = a.position_id
              AND p.transaction_to = 'infinity'::timestamptz
              AND p.is_active
              AND p.org_unit_id = a.org_unit_id);
    IF v_missing <> 0 THEN
        RAISE EXCEPTION '自检失败：% 条任职的 position_id 不存在/停用/跨组织', v_missing;
    END IF;
    -- 快照必须与任职源一致（ADR-019 R5：漏写列会让岗位源永久为空）
    SELECT count(*) INTO v_missing
      FROM orgauth_assign.assignment a
      JOIN orgauth_authz.authz_assignment_snapshot s
        ON s.tenant_id = a.tenant_id
       AND s.assignment_id = a.assignment_id
       AND s.version_no = a.version_no
     WHERE a.tenant_id = 'T-DEMO'
       AND s.position_id IS DISTINCT FROM a.position_id;
    IF v_missing <> 0 THEN
        RAISE EXCEPTION '自检失败：% 条快照的 position_id 与任职源不一致', v_missing;
    END IF;

    -- 每个当前组织节点恰有 1 条当前归属、1 条当前隔离快照
    SELECT count(*) INTO v_missing
      FROM orgauth_org.org_unit u
     WHERE u.tenant_id = 'T-DEMO'
       AND u.transaction_to = 'infinity'::timestamptz
       AND (SELECT count(*) FROM orgauth_org.org_isolation_membership m
             WHERE m.tenant_id = u.tenant_id AND m.org_unit_id = u.org_unit_id
               AND m.transaction_to = 'infinity'::timestamptz) <> 1;
    IF v_missing <> 0 THEN
        RAISE EXCEPTION '自检失败：% 个组织节点的当前隔离归属不是恰好 1 条', v_missing;
    END IF;

    SELECT count(*) INTO v_missing
      FROM orgauth_org.org_unit u
     WHERE u.tenant_id = 'T-DEMO'
       AND u.transaction_to = 'infinity'::timestamptz
       AND NOT EXISTS (SELECT 1 FROM orgauth_authz.authz_org_isolation_snapshot s
                        WHERE s.tenant_id = u.tenant_id AND s.org_unit_id = u.org_unit_id
                          AND s.transaction_to = 'infinity'::timestamptz);
    IF v_missing <> 0 THEN
        RAISE EXCEPTION '自检失败：% 个组织节点缺当前隔离快照', v_missing;
    END IF;

    -- 集合 member_count 必须等于快照去重组织数
    SELECT count(*) INTO v_members_ok
      FROM orgauth_authz.authz_collection c
     WHERE c.tenant_id = 'T-DEMO'
       AND c.member_count = (SELECT count(DISTINCT s.org_unit_id)
                               FROM orgauth_authz.authz_collection_member_snapshot s
                              WHERE s.tenant_id = c.tenant_id
                                AND s.collection_id = c.collection_id
                                AND s.collection_version = c.current_version);
    IF v_members_ok <> 2 THEN
        RAISE EXCEPTION '自检失败：两个集合的 member_count 与快照不一致';
    END IF;

    -- 演示管理员可用性自检（阻断性缺陷的兜底）：
    -- 没有有效任职 / 没有任职快照 / 角色分配没覆盖前端必需权限，都必须让脚本失败，
    -- 而不是留下一个"能登录但进不去"的系统。
    IF NOT EXISTS (
        SELECT 1
          FROM orgauth_assign.assignment a
         WHERE a.tenant_id = 'T-DEMO'
           AND a.party_id = 'P-DEMO-001'
           AND a.record_status = 'ACTIVE'
           AND a.transaction_to = 'infinity'::timestamptz
           AND a.valid_from <= now()
           AND a.valid_to > now()
    ) THEN
        RAISE EXCEPTION '自检失败：演示管理员 P-DEMO-001 无有效任职';
    END IF;

    IF NOT EXISTS (
        SELECT 1
          FROM orgauth_authz.authz_assignment_snapshot s
         WHERE s.tenant_id = 'T-DEMO'
           AND s.party_id = 'P-DEMO-001'
           AND s.record_status = 'ACTIVE'
           AND s.transaction_to = 'infinity'::timestamptz
           AND s.valid_to = 'infinity'::timestamptz
    ) THEN
        RAISE EXCEPTION '自检失败：演示管理员 P-DEMO-001 的任职快照缺失（/auth/me 将读不到角色）';
    END IF;

    IF (
        SELECT count(DISTINCT p.permission_code)
          FROM orgauth_authz.authz_assignment_snapshot s
          JOIN orgauth_authz.role_assignment ra
            ON ra.tenant_id = s.tenant_id
           AND ra.carrier_type = 'ASSIGNMENT'
           AND ra.carrier_id = s.assignment_id
           AND ra.transaction_to = 'infinity'::timestamptz
           AND ra.valid_to = 'infinity'::timestamptz
          JOIN orgauth_authz.role r
            ON r.tenant_id = ra.tenant_id AND r.role_id = ra.role_id AND r.is_active
          JOIN orgauth_authz.role_permission rp
            ON rp.tenant_id = r.tenant_id AND rp.role_id = r.role_id
           AND rp.transaction_to = 'infinity'::timestamptz
           AND rp.valid_to = 'infinity'::timestamptz
          JOIN orgauth_authz.permission p
            ON p.tenant_id = rp.tenant_id AND p.permission_id = rp.permission_id AND p.is_active
         WHERE s.tenant_id = 'T-DEMO'
           AND s.party_id = 'P-DEMO-001'
           AND p.permission_code IN ('org:read', 'role:update', 'audit:read')
    ) <> 3 THEN
        RAISE EXCEPTION '自检失败：P-DEMO-001 的角色分配未覆盖 org:read / role:update / audit:read';
    END IF;

    -- 控制台按钮的权限码必须齐全且挂在正确资源上（缺一个就"按钮永远灰"）：
    -- change:create / change:execute → change；resource:register → resource；
    -- org:freeze / org:dissolve → org。GROUP_ADMIN 必须全授。
    IF (
        SELECT count(*)
          FROM orgauth_authz.permission p
          JOIN orgauth_authz.resource_type rt
            ON rt.tenant_id = p.tenant_id AND rt.resource_type_id = p.resource_type_id
         WHERE p.tenant_id = 'T-DEMO'
           AND p.is_active
           AND (p.permission_code, rt.resource_code) IN (
                ('change:create',   'change'),
                ('change:execute',  'change'),
                ('resource:register','resource'),
                ('org:freeze',      'org'),
                ('org:dissolve',    'org'))
    ) <> 5 THEN
        RAISE EXCEPTION '自检失败：change:create / change:execute / resource:register / org:freeze / org:dissolve 未全部挂在正确资源上';
    END IF;

    IF (
        SELECT count(DISTINCT p.permission_code)
          FROM orgauth_authz.role r
          JOIN orgauth_authz.role_permission rp
            ON rp.tenant_id = r.tenant_id AND rp.role_id = r.role_id
           AND rp.transaction_to = 'infinity'::timestamptz
           AND rp.valid_to = 'infinity'::timestamptz
          JOIN orgauth_authz.permission p
            ON p.tenant_id = rp.tenant_id AND p.permission_id = rp.permission_id AND p.is_active
         WHERE r.tenant_id = 'T-DEMO'
           AND r.role_code = 'GROUP_ADMIN'
           AND p.permission_code IN ('change:create', 'change:execute', 'resource:register',
                                     'org:freeze', 'org:dissolve')
    ) <> 5 THEN
        RAISE EXCEPTION '自检失败：GROUP_ADMIN 未授予全部 5 个新权限码';
    END IF;

    -- -----------------------------------------------------------------
    -- ★ 时点口径自洽（2026-11-19 修复，客户一眼能看出的矛盾）
    --
    -- 症状：组织/层级/岗位原来都是 2026-01-01 生效，任职却从 2023-01 开始，
    --       时光机拖到 2024-06-01 → 人员 7 / 岗位 0 / 组织 0：
    --       “7 个人在上班，却没有任何部门和岗位” —— 人比他的部门早存在三年，
    --       客户会直接问“2024 年这个人在哪个部门上班？”。
    -- 修法：三张表的 valid_from 前移到 2022-01-01（valid_to 仍 infinity），
    --       并用下面的断言把这条口径钉死，以后再改回去会直接失败。
    --
    -- 1) 硬约束：任何任职的 valid_from 早于其组织的 valid_from
    --    → 演示数据不自洽，直接 RAISE EXCEPTION 整单回滚。
    -- -----------------------------------------------------------------
    SELECT count(*) INTO v_asg_before_org
      FROM orgauth_assign.assignment a
      JOIN orgauth_org.org_unit o
        ON o.tenant_id = a.tenant_id
       AND o.org_unit_id = a.org_unit_id
       AND o.transaction_to = 'infinity'::timestamptz
     WHERE a.tenant_id = 'T-DEMO'
       AND a.transaction_to = 'infinity'::timestamptz
       AND a.valid_from < o.valid_from;
    IF v_asg_before_org > 0 THEN
        SELECT string_agg(format('%s（任职 %s 早于组织 %s 的 %s）',
                                 a.assignment_id, a.valid_from::date,
                                 o.org_unit_id, o.valid_from::date), '；' ORDER BY a.assignment_id)
          INTO v_bad_asg
          FROM orgauth_assign.assignment a
          JOIN orgauth_org.org_unit o
            ON o.tenant_id = a.tenant_id
           AND o.org_unit_id = a.org_unit_id
           AND o.transaction_to = 'infinity'::timestamptz
         WHERE a.tenant_id = 'T-DEMO'
           AND a.transaction_to = 'infinity'::timestamptz
           AND a.valid_from < o.valid_from;
        RAISE EXCEPTION '演示数据不自洽：% 条任职的 valid_from 早于其组织的 valid_from（人比部门早存在）：%',
            v_asg_before_org, v_bad_asg;
    END IF;

    -- 2) 同一类错误：岗位早于其挂靠的组织生效
    SELECT count(*) INTO v_pos_before_org
      FROM orgauth_org.position p
      JOIN orgauth_org.org_unit o
        ON o.tenant_id = p.tenant_id
       AND o.org_unit_id = p.org_unit_id
       AND o.transaction_to = 'infinity'::timestamptz
     WHERE p.tenant_id = 'T-DEMO'
       AND p.transaction_to = 'infinity'::timestamptz
       AND p.valid_from < o.valid_from;
    IF v_pos_before_org > 0 THEN
        RAISE EXCEPTION '演示数据不自洽：% 个岗位的 valid_from 早于其所属组织', v_pos_before_org;
    END IF;

    -- 3) 两个关键时点必须自洽：2021-01-01 三者同为 0（集团尚未成立）；
    --    2024-06-01 组织/岗位/人员同时在场（不能只出现其中一部分）。
    SELECT
        (SELECT count(*) FROM orgauth_org.org_unit o
          WHERE o.tenant_id = 'T-DEMO' AND o.transaction_to = 'infinity'::timestamptz
            AND o.valid_from <= v_t2021 AND o.valid_to > v_t2021),
        (SELECT count(*) FROM orgauth_org.position p
          WHERE p.tenant_id = 'T-DEMO' AND p.transaction_to = 'infinity'::timestamptz
            AND p.valid_from <= v_t2021 AND p.valid_to > v_t2021),
        (SELECT count(*) FROM orgauth_core.party pt
          WHERE pt.tenant_id = 'T-DEMO'
            AND EXISTS (SELECT 1 FROM orgauth_assign.assignment e
                         WHERE e.tenant_id = pt.tenant_id
                           AND e.party_id = pt.party_id
                           AND e.record_status = 'ACTIVE'
                           AND e.valid_from <= v_t2021
                           AND e.valid_to   >  v_t2021
                           AND e.transaction_to = 'infinity'::timestamptz))
      INTO v_orgs_2021, v_pos_2021, v_people_2021;

    IF v_orgs_2021 <> 0 OR v_pos_2021 <> 0 OR v_people_2021 <> 0 THEN
        RAISE EXCEPTION '时点口径自洽失败：2021-01-01 应为 组织 0 / 岗位 0 / 人员 0，实际 % / % / %',
            v_orgs_2021, v_pos_2021, v_people_2021;
    END IF;

    SELECT
        (SELECT count(*) FROM orgauth_org.org_unit o
          WHERE o.tenant_id = 'T-DEMO' AND o.transaction_to = 'infinity'::timestamptz
            AND o.valid_from <= v_t2024 AND o.valid_to > v_t2024),
        (SELECT count(*) FROM orgauth_org.position p
          WHERE p.tenant_id = 'T-DEMO' AND p.transaction_to = 'infinity'::timestamptz
            AND p.valid_from <= v_t2024 AND p.valid_to > v_t2024),
        (SELECT count(*) FROM orgauth_core.party pt
          WHERE pt.tenant_id = 'T-DEMO'
            AND EXISTS (SELECT 1 FROM orgauth_assign.assignment e
                         WHERE e.tenant_id = pt.tenant_id
                           AND e.party_id = pt.party_id
                           AND e.record_status = 'ACTIVE'
                           AND e.valid_from <= v_t2024
                           AND e.valid_to   >  v_t2024
                           AND e.transaction_to = 'infinity'::timestamptz))
      INTO v_orgs_2024, v_pos_2024, v_people_2024;

    IF v_orgs_2024 <> 30 OR v_pos_2024 <> 8 OR v_people_2024 = 0 THEN
        RAISE EXCEPTION '时点口径自洽失败：2024-06-01 应为 组织 30 / 岗位 8 / 人员 >0，实际 % / % / %（三者必须同时在场）',
            v_orgs_2024, v_pos_2024, v_people_2024;
    END IF;

    -- 4) 可演示的调岗历史必须留着：刘丽 2024-06-01 在「集团审计部」，
    --    而不是被压成和所有人都一样的单段任职（压平了故事就没了）。
    IF NOT EXISTS (
        SELECT 1
          FROM orgauth_assign.assignment a
         WHERE a.tenant_id = 'T-DEMO'
           AND a.party_id = 'P-LIULI'
           AND a.org_unit_id = 'OU-GROUP-AUDIT'
           AND a.transaction_to = 'infinity'::timestamptz
           AND a.valid_from <= v_t2024 AND a.valid_to > v_t2024
    ) THEN
        RAISE EXCEPTION '自检失败：刘丽在 2024-06-01 的任职应落在「集团审计部」OU-GROUP-AUDIT（调岗历史被改坏了）';
    END IF;
END
$do$;

COMMIT;

-- ---------------------------------------------------------------------------
-- 15. 打印各表行数（演示前一眼核对）
-- ---------------------------------------------------------------------------
SET app.current_tenant = 'T-DEMO';

SELECT 'tenant'                         AS table_name, count(*) AS rows FROM orgauth_core.tenant WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'org_view_definition',        count(*) FROM orgauth_org.org_view_definition WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'org_unit',                   count(*) FROM orgauth_org.org_unit WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'org_hierarchy',              count(*) FROM orgauth_org.org_hierarchy WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'isolation_unit',             count(*) FROM orgauth_org.isolation_unit WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'org_isolation_membership',   count(*) FROM orgauth_org.org_isolation_membership WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'party',                      count(*) FROM orgauth_core.party WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'position',                   count(*) FROM orgauth_org.position WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'assignment',                 count(*) FROM orgauth_assign.assignment WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'assignment_with_position',   count(*) FROM orgauth_assign.assignment WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity' AND position_id IS NOT NULL
UNION ALL SELECT 'assignment_empty_position',  count(*) FROM orgauth_assign.assignment WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity' AND position_id IS NULL
UNION ALL SELECT 'role_assignment_position',   count(*) FROM orgauth_authz.role_assignment WHERE tenant_id = 'T-DEMO' AND carrier_type = 'POSITION' AND transaction_to = 'infinity'
UNION ALL SELECT 'authz_assignment_snapshot',  count(*) FROM orgauth_authz.authz_assignment_snapshot WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'authz_org_path_snapshot',    count(*) FROM orgauth_authz.authz_org_path_snapshot WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'authz_org_isolation_snapshot', count(*) FROM orgauth_authz.authz_org_isolation_snapshot WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'resource_type',              count(*) FROM orgauth_authz.resource_type WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'permission',                 count(*) FROM orgauth_authz.permission WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'role',                       count(*) FROM orgauth_authz.role WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'role_permission',            count(*) FROM orgauth_authz.role_permission WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'scope_policy',               count(*) FROM orgauth_authz.scope_policy WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'role_scope_policy',          count(*) FROM orgauth_authz.role_scope_policy WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'role_assignment',            count(*) FROM orgauth_authz.role_assignment WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'role_assignment_time_window',count(*) FROM orgauth_authz.role_assignment WHERE tenant_id = 'T-DEMO' AND time_window IS NOT NULL
UNION ALL SELECT 'isolation_penetration_grant',count(*) FROM orgauth_authz.isolation_penetration_grant WHERE tenant_id = 'T-DEMO' AND is_active
UNION ALL SELECT 'authz_collection',           count(*) FROM orgauth_authz.authz_collection WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'authz_collection_member',    count(*) FROM orgauth_authz.authz_collection_member WHERE tenant_id = 'T-DEMO' AND transaction_to = 'infinity'
UNION ALL SELECT 'authz_collection_member_snapshot', count(*) FROM orgauth_authz.authz_collection_member_snapshot WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'collection_unit_count',      count(*) FROM orgauth_authz.collection_unit_count WHERE tenant_id = 'T-DEMO'
UNION ALL SELECT 'collection_view_unit_count', count(*) FROM orgauth_authz.collection_view_unit_count WHERE tenant_id = 'T-DEMO'
ORDER BY table_name;

-- 场景段接下来仍要写 FORCE RLS 表（role / scope_policy / role_scope_policy / org_change_event），
-- 必须保持租户上下文：原先此处 RESET 后继续 INSERT，在 rc2 现场重装时触发
--   42501 new row violates row-level security policy for table "role"
SET app.current_tenant = 'T-DEMO';

-- ---------------------------------------------------------------------------
-- 场景：拆部门（SPLIT）演示用的范围策略
-- 用现有部门 OU-GROUP-STRATEGY 作为"待拆部门"，不新增组织/人员/岗位，
-- 保持 verify 基线 30/14/8 不变。拆分后这条策略会成为"孤儿策略"，
-- 正好用来演示"拆之前先看影响预览"。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ROLE-SC-SPLIT-DEMO', 'T-DEMO', 'SC_SPLIT_DEMO', '拆分演示角色', 'ORG', TRUE,
     'SCENARIO', now(), 'SCENARIO', now())
ON CONFLICT (tenant_id, role_code) DO UPDATE SET role_name = EXCLUDED.role_name, is_active = TRUE;

INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value,
     view_id, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('SP-SC-SPLIT-TARGET', 'T-DEMO', '拆分演示-战略部整棵子树', 'ORG_TREE',
     '{"org_unit_id":"OU-GROUP-STRATEGY"}'::jsonb, 'V-ADMIN-DEMO', TRUE,
     'SCENARIO', now(), 'SCENARIO', now())
ON CONFLICT (policy_id) DO UPDATE SET scope_rule_value = EXCLUDED.scope_rule_value, is_active = TRUE;

INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
     record_status, version_no, valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RSP-SC-SPLIT-1', 'T-DEMO', 'ROLE-SC-SPLIT-DEMO', 'SP-SC-SPLIT-TARGET', NULL,
     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SCENARIO', now(), 'SCENARIO', now())
ON CONFLICT DO NOTHING;
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- 场景：组织变更单样例（界面「组织变更」页可见）
-- 注意：界面显示的是 change_no，不是 change_id。
-- 生效日用 CURRENT_DATE，避免出现"超过 24h 未物化"的红条。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_change_event
    (change_id, change_no, tenant_id, change_type, target_scope, target_org_unit_id, status,
     effect_date, operator_id, approved_by, approved_at, executed_at, executed_by,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('CHG-SC-SPLIT-01', 'CHG-20260101-LIT-01', 'T-DEMO', 'SPLIT', 'ORG', 'OU-GROUP-RD', 'EFFECTIVE',
     CURRENT_DATE, 'PC-DEMO-001', 'PC-DEMO-001', now(), now(), 'PC-DEMO-001',
     'SEED', now(), 'SEED', now())
ON CONFLICT (change_id) DO NOTHING;

INSERT INTO orgauth_org.org_change_event
    (change_id, change_no, tenant_id, change_type, target_scope, target_org_unit_id, status,
     effect_date, operator_id, parent_change_id, approved_by, approved_at, executed_at, executed_by,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('CHG-SC-RB-01', 'CHG-20260601--RB-01', 'T-DEMO', 'ROLLBACK', 'ORG', 'OU-GROUP-RD', 'ROLLED_BACK',
     CURRENT_DATE, 'PC-DEMO-001', 'CHG-SC-SPLIT-01', 'PC-DEMO-001', now(), now(), 'PC-DEMO-001',
     'SEED', now(), 'SEED', now())
ON CONFLICT (change_id) DO NOTHING;

RESET app.current_tenant;
