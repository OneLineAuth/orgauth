-- =============================================================================
-- OrgAuth· 演示管理员紧急修复（示例集团 / T-DEMO）
--
-- 背景（阻断性缺陷）：
--   demo-seed.sql 重建演示数据后没有 P-DEMO-001 的任职，导致本地管理员
--   admin 登录成功，但 /api/v1/auth/me 的 roles/permissions 为空，前端把
--   所有页面判为无权限，只能停在「业务只读视图」。
--
-- 本脚本做什么（只补管理员，不重建整套演示数据）：
--   1. 补 P-DEMO-001 人员 + 集团综合管理部主任职（OU-GROUP-ADMIN）
--   2. 补角色权限点 role:update，并授予 GROUP_ADMIN（GLOBAL 全域角色）
--   3. 把 GROUP_ADMIN 授给该任职
--   4. 补 3 条 ROOT → 子单元的隔离穿透（与集团管理员同口径，保证全域可见）
--   5. 幂等回填 authz 快照（任职/组织路径/隔离归属/视图）
--   6. 末尾自检：缺任职、缺快照、缺必需权限都 RAISE EXCEPTION
--
-- 幂等：全部 INSERT ... ON CONFLICT DO UPDATE/NOTHING；可重复执行。
-- 适用：由 demo-seed.sql 建出的 T-DEMO 库；也适用于旧模板打补丁。
--
-- 用法：
--   psql -h 127.0.0.1 -U postgres -d orgauth -v ON_ERROR_STOP=1 \
--        -f platform/sql/demo/demo-fix-admin.sql
-- =============================================================================

SET search_path = orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, public;

BEGIN;

SET LOCAL app.current_tenant = 'T-DEMO';

-- ---------------------------------------------------------------------------
-- 1. 演示管理员人员与主职（集团本部综合管理部）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('P-DEMO-001', 'T-DEMO', 'PC-DEMO-001', 'PERSON', '演示管理员', TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (party_id) DO UPDATE
    SET name       = EXCLUDED.name,
        is_active  = TRUE,
        updated_by = 'SEED',
        updated_at = now();

INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, position_id,
     org_nature, legal_entity_id, is_primary, assignment_type,
     record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ASG-DEMO-ADMIN', 'T-DEMO', 'P-DEMO-001', 'OU-GROUP-ADMIN', NULL,
     'EMPLOYMENT', 'LE-DEMO-GROUP', TRUE, 'PRIMARY',
     'ACTIVE', 1,
     '2024-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now())
ON CONFLICT (assignment_id, version_no) DO UPDATE
    SET party_id       = EXCLUDED.party_id,
        org_unit_id    = EXCLUDED.org_unit_id,
        org_nature     = EXCLUDED.org_nature,
        legal_entity_id= EXCLUDED.legal_entity_id,
        is_primary     = EXCLUDED.is_primary,
        assignment_type= EXCLUDED.assignment_type,
        record_status  = 'ACTIVE',
        valid_from     = EXCLUDED.valid_from,
        valid_to       = 'infinity',
        transaction_to = 'infinity',
        updated_by     = 'SEED',
        updated_at     = now();

-- ---------------------------------------------------------------------------
-- 2. role:update 权限点 + 授予 GROUP_ADMIN
--    GROUP_ADMIN 是 scope_type=GLOBAL + SP-GROUP-ALL（ALL）的全域角色。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list,
     is_active, created_by, created_at, updated_by, updated_at)
VALUES ('RT-ROLE', 'T-DEMO', 'role', '角色', '["update"]'::jsonb, TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, resource_code) DO UPDATE
    SET resource_name = EXCLUDED.resource_name,
        action_list   = EXCLUDED.action_list,
        is_active     = TRUE,
        updated_by    = 'SEED',
        updated_at    = now();

INSERT INTO orgauth_authz.permission
    (permission_id, tenant_id, resource_type_id, permission_code, permission_name,
     is_active, created_by, created_at, updated_by, updated_at)
VALUES ('PM-ROLE-UPDATE', 'T-DEMO', 'RT-ROLE', 'role:update', '角色-修改', TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, permission_code) DO UPDATE
    SET resource_type_id = EXCLUDED.resource_type_id,
        permission_name  = EXCLUDED.permission_name,
        is_active        = TRUE,
        updated_by       = 'SEED',
        updated_at       = now();

INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-GA-ROLE-UPDATE', 'T-DEMO', 'ROLE-GROUP-ADMIN', 'PM-ROLE-UPDATE',
     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now())
ON CONFLICT (role_permission_id, version_no) DO UPDATE
    SET role_id        = EXCLUDED.role_id,
        permission_id  = EXCLUDED.permission_id,
        record_status  = 'ACTIVE',
        valid_from     = EXCLUDED.valid_from,
        valid_to       = 'infinity',
        transaction_to = 'infinity',
        updated_by     = 'SEED',
        updated_at     = now();

-- ---------------------------------------------------------------------------
-- 3. 把 GROUP_ADMIN 授给演示管理员主职
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
     time_window, record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RA-DEMO-ADMIN', 'T-DEMO', 'ROLE-GROUP-ADMIN', 'ASSIGNMENT', 'ASG-DEMO-ADMIN',
     NULL, 'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now())
ON CONFLICT (role_assignment_id, version_no) DO UPDATE
    SET role_id        = EXCLUDED.role_id,
        carrier_type   = EXCLUDED.carrier_type,
        carrier_id     = EXCLUDED.carrier_id,
        time_window    = NULL,
        record_status  = 'ACTIVE',
        valid_from     = EXCLUDED.valid_from,
        valid_to       = 'infinity',
        transaction_to = 'infinity',
        updated_by     = 'SEED',
        updated_at     = now();

-- ---------------------------------------------------------------------------
-- 4. 全域可见：ROOT → 三个子单元的隔离穿透（仅补 P-DEMO-001）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.isolation_penetration_grant
    (grant_id, tenant_id, subject_type, subject_id,
     from_isolation_unit_id, target_isolation_unit_id, target_path,
     resource_type, reason, approved_by,
     valid_from, valid_to, is_active,
     created_by, created_at, updated_by, updated_at)
SELECT v.grant_id, 'T-DEMO', 'PARTY', 'P-DEMO-001',
       r.isolation_unit_id, iu.isolation_unit_id, iu.path,
       NULL, v.reason, 'P-CHENGMIN',
       '2026-01-01T00:00:00Z', 'infinity', TRUE,
       'SEED', now(), 'SEED', now()
  FROM (VALUES
        ('IPG-DEMO-PLANTA', 'IU_PLANTA',    '演示管理员跨电厂A全域巡检'),
        ('IPG-DEMO-PLANTB', 'IU_PLANTB',    '演示管理员跨电厂B全域巡检'),
        ('IPG-DEMO-NE',     'IU_NEWENERGY', '演示管理员跨新能源公司巡检')
       ) AS v(grant_id, target_unit, reason)
  JOIN orgauth_org.isolation_unit iu
    ON iu.tenant_id = 'T-DEMO' AND iu.isolation_unit_id = v.target_unit
  CROSS JOIN (SELECT isolation_unit_id FROM orgauth_org.isolation_unit
               WHERE tenant_id = 'T-DEMO' AND is_root) r
ON CONFLICT (grant_id) DO UPDATE
    SET subject_id             = EXCLUDED.subject_id,
        from_isolation_unit_id = EXCLUDED.from_isolation_unit_id,
        target_isolation_unit_id = EXCLUDED.target_isolation_unit_id,
        target_path            = EXCLUDED.target_path,
        reason                 = EXCLUDED.reason,
        approved_by            = EXCLUDED.approved_by,
        is_active              = TRUE,
        updated_by             = 'SEED',
        updated_at             = now();

-- ---------------------------------------------------------------------------
-- 5. 幂等回填 authz 快照（/auth/me、/check 只读这些表）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_assignment_snapshot
    (tenant_id, assignment_id, version_no, party_id, org_unit_id, is_primary,
     assignment_type, org_nature, record_status,
     valid_from, valid_to, transaction_from, transaction_to,
     source_message_id, synced_at, legal_entity_id)
SELECT a.tenant_id, a.assignment_id, a.version_no, a.party_id, a.org_unit_id, a.is_primary,
       a.assignment_type, a.org_nature, a.record_status,
       a.valid_from, a.valid_to, a.transaction_from, a.transaction_to,
       NULL, now(), a.legal_entity_id
  FROM orgauth_assign.assignment a
 WHERE a.tenant_id = 'T-DEMO'
ON CONFLICT (tenant_id, assignment_id, version_no) DO UPDATE
    SET party_id         = EXCLUDED.party_id,
        org_unit_id      = EXCLUDED.org_unit_id,
        is_primary       = EXCLUDED.is_primary,
        assignment_type  = EXCLUDED.assignment_type,
        org_nature       = EXCLUDED.org_nature,
        record_status    = EXCLUDED.record_status,
        valid_from       = EXCLUDED.valid_from,
        valid_to         = EXCLUDED.valid_to,
        transaction_from = EXCLUDED.transaction_from,
        transaction_to   = EXCLUDED.transaction_to,
        synced_at        = now(),
        legal_entity_id  = EXCLUDED.legal_entity_id;

INSERT INTO orgauth_authz.authz_org_path_snapshot
    (tenant_id, hierarchy_id, version_no, view_id, parent_id, child_id,
     path, depth, record_status, valid_from, valid_to,
     transaction_from, transaction_to, source_message_id, synced_at)
SELECT h.tenant_id, h.hierarchy_id, h.version_no, h.view_id, h.parent_id, h.child_id,
       h.path, h.depth, h.record_status, h.valid_from, h.valid_to,
       h.transaction_from, h.transaction_to, NULL, now()
  FROM orgauth_org.org_hierarchy h
 WHERE h.tenant_id = 'T-DEMO'
ON CONFLICT DO NOTHING;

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

INSERT INTO orgauth_authz.authz_org_view_snapshot
    (tenant_id, view_id, view_code, view_name, is_active, source_message_id, synced_at)
SELECT v.tenant_id, v.view_id, v.view_code, v.view_name, v.is_active, NULL, now()
  FROM orgauth_org.org_view_definition v
 WHERE v.tenant_id = 'T-DEMO'
ON CONFLICT (tenant_id, view_id) DO UPDATE
    SET view_code = EXCLUDED.view_code,
        view_name = EXCLUDED.view_name,
        is_active = EXCLUDED.is_active,
        synced_at = now();

-- ---------------------------------------------------------------------------
-- 6. 事务内自检：管理员不可用就让脚本失败
-- ---------------------------------------------------------------------------
DO $do$
BEGIN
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
        RAISE EXCEPTION '修复自检失败：P-DEMO-001 仍无有效任职';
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
        RAISE EXCEPTION '修复自检失败：P-DEMO-001 的任职快照仍缺失';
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
        RAISE EXCEPTION '修复自检失败：P-DEMO-001 仍未覆盖 org:read / role:update / audit:read';
    END IF;
END
$do$;

COMMIT;

-- 修复结果一览
SET app.current_tenant = 'T-DEMO';
SELECT 'P-DEMO-001 assignment' AS item, count(*) AS rows
  FROM orgauth_assign.assignment
 WHERE tenant_id = 'T-DEMO' AND party_id = 'P-DEMO-001'
   AND transaction_to = 'infinity'::timestamptz
UNION ALL
SELECT 'P-DEMO-001 role_assignment', count(*)
  FROM orgauth_authz.role_assignment ra
  JOIN orgauth_authz.authz_assignment_snapshot s
    ON s.tenant_id = ra.tenant_id AND s.assignment_id = ra.carrier_id
 WHERE ra.tenant_id = 'T-DEMO' AND s.party_id = 'P-DEMO-001'
   AND ra.transaction_to = 'infinity'::timestamptz
UNION ALL
SELECT 'P-DEMO-001 permissions', count(DISTINCT p.permission_code)
  FROM orgauth_authz.authz_assignment_snapshot s
  JOIN orgauth_authz.role_assignment ra
    ON ra.tenant_id = s.tenant_id AND ra.carrier_id = s.assignment_id
   AND ra.carrier_type = 'ASSIGNMENT' AND ra.transaction_to = 'infinity'::timestamptz
  JOIN orgauth_authz.role r ON r.tenant_id = ra.tenant_id AND r.role_id = ra.role_id AND r.is_active
  JOIN orgauth_authz.role_permission rp ON rp.tenant_id = r.tenant_id AND rp.role_id = r.role_id
   AND rp.transaction_to = 'infinity'::timestamptz
  JOIN orgauth_authz.permission p ON p.tenant_id = rp.tenant_id AND p.permission_id = rp.permission_id AND p.is_active
 WHERE s.tenant_id = 'T-DEMO' AND s.party_id = 'P-DEMO-001';

RESET app.current_tenant;
