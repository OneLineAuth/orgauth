-- =============================================================================
-- OrgAuth· 演示数据初始化（G1）
--
-- 用途：在**已完成 V1..V27 迁移、但没有任何业务数据**的干净库上，
--       独立生成一套可演示的最小数据；不依赖 demo-reset.sql 的前置租户/视图，
--       也不引用 demo-seed-*.sql。
--
--       本脚本自洽：T-DEMO 的 ROOT 隔离单元在本文件内创建（V25/V26 的
--       BEFORE INSERT 触发器要求租户先有 ROOT，否则插入 org_unit 被 23514 拒绝），
--       隔离归属快照也在本文件末尾幂等回填；**不需要**先单独执行
--       ops/ensure-tenant-root.sql 或其它前置脚本。
--
-- 用法：
--   psql -v ON_ERROR_STOP=1 -h 127.0.0.1 -U orgauth_migrator -d orgauth -f init-demo.sql
--
-- 幂等：重复执行不报错、不重复插入（全部 INSERT ... ON CONFLICT DO NOTHING/UPDATE）。
--       租户、ROOT 隔离单元、视图、法人、人员、组织、任职、角色、权限、
--       role_assignment、scope_policy、隔离归属快照都按稳定业务 ID 写入，
--       重跑只补齐缺失行。
--
-- 注意：
--   1. 本脚本写源表，并幂等回填 orgauth_authz.authz_org_isolation_snapshot
--      （隔离归属快照，源自 org_isolation_membership）；**不写**
--      orgauth_authz.authz_assignment_snapshot —— 后者由 authz 回填接口生成
--      （见 start-services.sh 与文末说明）。
--   2. org_hierarchy.view_id 非空，脚本用 (tenant_id, view_code) 解析视图 ID，
--      即使视图已由开通流程创建、ID 与演示值不同也能正确挂接。
--   3. org_hierarchy.path 的 label 使用 org_unit_id（ADR-009）。
--      ltree label 只允许 [A-Za-z0-9_]，因此演示组织使用纯数字 ID。
--   4. 不含任何客户名称/编码；仅 "演示" 字样的虚构数据。
-- =============================================================================

SET search_path = orgauth_core, orgauth_org, orgauth_assign, orgauth_authz, public;

BEGIN;

-- RLS 上下文：V7 对业务表启用 FORCE RLS；脚本以迁移账号/超级用户执行均可，
-- 但显式设置租户才能保证非超级用户（如 orgauth_migrator）写入通过 WITH CHECK。
SET LOCAL app.current_tenant = 'T-DEMO';

-- ---------------------------------------------------------------------------
-- 1. 租户
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.tenant
    (tenant_id, tenant_name, policy_version, license_status, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('T-DEMO', '演示租户', 1, 'ACTIVE', TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id) DO UPDATE
    SET tenant_name = EXCLUDED.tenant_name,
        is_active   = TRUE,
        updated_by  = 'SEED',
        updated_at  = now();

-- ---------------------------------------------------------------------------
-- 1b. T-DEMO 的 ROOT 隔离单元（必须在插入组织节点之前）
--     V25/V26 的 tg_org_unit_default_isolation 是 fail-closed：租户没有 ROOT
--     隔离单元时，插入 org_unit 直接 23514 拒绝。新建租户因此必须自洽地补根。
--     写法与 ops/ensure-tenant-root.sql 一致：同租户已有 ROOT 则跳过（幂等）。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.isolation_unit
    (isolation_unit_id, tenant_id, unit_code, unit_name,
     parent_unit_id, path, depth, is_root, is_active)
SELECT
    'IU-ROOT-' || CASE
        WHEN length('T-DEMO') <= 24 THEN 'T-DEMO'
        ELSE substr(md5('T-DEMO'), 1, 24)
    END,
    'T-DEMO',
    'ROOT',
    '隔离根单元',
    NULL,
    'ROOT'::ltree,
    1,
    TRUE,
    TRUE
WHERE NOT EXISTS (
        SELECT 1
          FROM orgauth_org.isolation_unit u
         WHERE u.tenant_id = 'T-DEMO'
           AND u.is_root
      )
ON CONFLICT DO NOTHING;

-- 防御性断言：ROOT 必须恰为 1 个，否则后续组织插入必然失败（提前给出可读报错）
DO $do$
BEGIN
    IF (SELECT count(*) FROM orgauth_org.isolation_unit
         WHERE tenant_id = 'T-DEMO' AND is_root) <> 1 THEN
        RAISE EXCEPTION 'T-DEMO 的 ROOT 隔离单元不唯一，无法继续初始化（期望恰 1 个）'
            USING ERRCODE = '23514';
    END IF;
END
$do$;

-- ---------------------------------------------------------------------------
-- 2. 三个架构视图（allowed_org_natures 受 CHECK 限制：
--    只能取 EMPLOYMENT / VIRTUAL / HYBRID 的子集）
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

-- ---------------------------------------------------------------------------
-- 2b. 同步 authz 的视图快照（TD-007）
--
-- 前端「组织架构」页的视图下拉与默认视图，来自契约 §1 `GET /api/v1/auth/me`
-- 的 views 字段；authz 切读后读的是 authz_org_view_snapshot，不再跨 schema
-- JOIN org_view_definition。只建 org 视图而不同步快照，/auth/me 仍只返回旧视图，
-- 前端就会把不存在的视图当默认值 → org-tree 400 → 页面"加载失败"。
-- 因此这里幂等补齐快照，fresh 库和重跑都能立即演示三个视图。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_org_view_snapshot
    (tenant_id, view_id, view_code, view_name, is_active, source_message_id, synced_at)
SELECT v.tenant_id, v.view_id, v.view_code, v.view_name, v.is_active, NULL, now()
  FROM orgauth_org.org_view_definition v
 WHERE v.tenant_id = 'T-DEMO'
ON CONFLICT (tenant_id, view_id) DO UPDATE
    SET view_code  = EXCLUDED.view_code,
        view_name  = EXCLUDED.view_name,
        is_active  = EXCLUDED.is_active,
        synced_at  = now();

-- ---------------------------------------------------------------------------
-- 3. 法人主体（1 个）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.legal_entity
    (legal_entity_id, tenant_id, legal_name, tax_no, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('LE-DEMO-001', 'T-DEMO', '演示法人主体', NULL, TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (legal_entity_id) DO UPDATE
    SET legal_name = EXCLUDED.legal_name,
        is_active  = TRUE,
        updated_by = 'SEED',
        updated_at = now();

-- ---------------------------------------------------------------------------
-- 4. 人员（1 个）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_core.party
    (party_id, tenant_id, party_code, party_type, name, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES ('P-DEMO-001', 'T-DEMO', 'PC-DEMO-001', 'PERSON', '演示人员', TRUE,
        'SEED', now(), 'SEED', now())
ON CONFLICT (party_id) DO UPDATE
    SET name       = EXCLUDED.name,
        is_active  = TRUE,
        updated_by = 'SEED',
        updated_at = now();

-- ---------------------------------------------------------------------------
-- 5. 三个组织节点（1 根 + 2 子，均挂演示法人）
--    ID 为纯数字，保证可直接作为 ltree label（ADR-009）。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_unit
    (org_unit_id, tenant_id, org_code, org_name, org_nature, legal_entity_id,
     lifecycle_status, ext, record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('376908495238336512', 'T-DEMO', 'OU-DEMO-1', '演示总部', 'EMPLOYMENT', 'LE-DEMO-001',
     'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('376913914413322240', 'T-DEMO', 'OU-DEMO-A', '子部门A', 'EMPLOYMENT', 'LE-DEMO-001',
     'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('376913914836946944', 'T-DEMO', 'OU-DEMO-B', '子部门B', 'EMPLOYMENT', 'LE-DEMO-001',
     'NORMAL', '{}'::jsonb, 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 6. 层级树（ADMIN 视图）
--    view_id 非空且由 view_code 解析；path 的 label 就是 org_unit_id。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_org.org_hierarchy
    (hierarchy_id, tenant_id, view_id, parent_id, child_id, path, depth,
     record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
SELECT v.hierarchy_id, 'T-DEMO', v.view_id, v.parent_id, v.child_id,
       v.path::ltree, v.depth, 'ACTIVE', 1,
       '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
       'SEED', now(), 'SEED', now()
FROM (
    SELECT 'H-DEMO-1' AS hierarchy_id,
           (SELECT view_id FROM orgauth_org.org_view_definition
             WHERE tenant_id = 'T-DEMO' AND view_code = 'ADMIN') AS view_id,
           NULL::varchar AS parent_id,
           '376908495238336512' AS child_id,
           '376908495238336512' AS path,
           1 AS depth
    UNION ALL
    SELECT 'H-DEMO-A',
           (SELECT view_id FROM orgauth_org.org_view_definition
             WHERE tenant_id = 'T-DEMO' AND view_code = 'ADMIN'),
           '376908495238336512',
           '376913914413322240',
           '376908495238336512.376913914413322240',
           2
    UNION ALL
    SELECT 'H-DEMO-B',
           (SELECT view_id FROM orgauth_org.org_view_definition
             WHERE tenant_id = 'T-DEMO' AND view_code = 'ADMIN'),
           '376908495238336512',
           '376913914836946944',
           '376908495238336512.376913914836946944',
           2
) v
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 7. 任职（1 条，主任职；租户内唯一主职）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, position_id,
     org_nature, legal_entity_id, is_primary, assignment_type,
     record_status, version_no,
     valid_from, valid_to, transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('376912057481703424', 'T-DEMO', 'P-DEMO-001', '376908495238336512', NULL,
     'EMPLOYMENT', 'LE-DEMO-001', TRUE, 'PRIMARY',
     'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 8. 资源类型与权限（若干）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.resource_type
    (resource_type_id, tenant_id, resource_code, resource_name, action_list,
     is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('RT-ORG-DEMO', 'T-DEMO', 'org', '组织',
     '["read","update"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now()),
    ('RT-ORDER-DEMO', 'T-DEMO', 'order', '订单',
     '["read","delete"]'::jsonb, TRUE, 'SEED', now(), 'SEED', now())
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
    ('PM-ORG-READ-DEMO',   'T-DEMO', 'RT-ORG-DEMO',   'org:read',      '组织-查询', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORG-UPDATE-DEMO', 'T-DEMO', 'RT-ORG-DEMO',   'org:update',    '组织-修改', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORDER-READ-DEMO', 'T-DEMO', 'RT-ORDER-DEMO', 'order:read',    '订单-查询', TRUE, 'SEED', now(), 'SEED', now()),
    ('PM-ORDER-DEL-DEMO',  'T-DEMO', 'RT-ORDER-DEMO', 'order:delete',  '订单-删除', TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, permission_code) DO UPDATE
    SET permission_name = EXCLUDED.permission_name,
        is_active       = TRUE,
        updated_by      = 'SEED',
        updated_at      = now();

-- ---------------------------------------------------------------------------
-- 9. 两个角色
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role
    (role_id, tenant_id, role_code, role_name, scope_type, is_active,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('ROLE-DEPT-MGR-DEMO',  'T-DEMO', 'DEPT_MANAGER', '部门管理员', 'ORG', TRUE,
     'SEED', now(), 'SEED', now()),
    ('ROLE-AUTHZ-VIEW-DEMO','T-DEMO', 'ORG_VIEWER',   '组织查看员', 'ORG', TRUE,
     'SEED', now(), 'SEED', now())
ON CONFLICT (tenant_id, role_code) DO UPDATE
    SET role_name = EXCLUDED.role_name,
        is_active = TRUE,
        updated_by = 'SEED',
        updated_at = now();

-- 角色-权限（部门管理员 4 个；查看员 1 个）
INSERT INTO orgauth_authz.role_permission
    (role_permission_id, tenant_id, role_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RP-DEMO-1', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO',   'PM-ORG-READ-DEMO',   'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-DEMO-2', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO',   'PM-ORG-UPDATE-DEMO', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-DEMO-3', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO',   'PM-ORDER-READ-DEMO', 'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-DEMO-4', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO',   'PM-ORDER-DEL-DEMO',  'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now()),
    ('RP-DEMO-5', 'T-DEMO', 'ROLE-AUTHZ-VIEW-DEMO', 'PM-ORG-READ-DEMO',   'ACTIVE', 1,
     '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity', 'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 10. 数据范围策略：ORG_TREE 指向演示根组织（ADMIN 视图）
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.scope_policy
    (policy_id, tenant_id, policy_name, scope_rule_type, scope_rule_value,
     view_id, is_active, created_by, created_at, updated_by, updated_at)
VALUES
    ('SP-ORG-DEMO', 'T-DEMO', '演示组织子树', 'ORG_TREE',
     jsonb_build_object('org_unit_id', '376908495238336512'),
     (SELECT view_id FROM orgauth_org.org_view_definition
       WHERE tenant_id = 'T-DEMO' AND view_code = 'ADMIN'),
     TRUE, 'SEED', now(), 'SEED', now())
ON CONFLICT (policy_id) DO UPDATE
    SET scope_rule_value = EXCLUDED.scope_rule_value,
        view_id          = EXCLUDED.view_id,
        is_active        = TRUE,
        updated_by       = 'SEED',
        updated_at       = now();

-- 策略绑定到角色（不绑则策略不参与判定）
INSERT INTO orgauth_authz.role_scope_policy
    (role_scope_policy_id, tenant_id, role_id, policy_id, permission_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RSP-DEMO-1', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO', 'SP-ORG-DEMO', NULL,
     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------
-- 11. 角色分配（1 条）：把部门管理员授予演示主任职
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.role_assignment
    (role_assignment_id, tenant_id, role_id, carrier_type, carrier_id,
     record_status, version_no, valid_from, valid_to,
     transaction_from, transaction_to,
     created_by, created_at, updated_by, updated_at)
VALUES
    ('RA-DEMO-1', 'T-DEMO', 'ROLE-DEPT-MGR-DEMO', 'ASSIGNMENT', '376912057481703424',
     'ACTIVE', 1, '2026-01-01T00:00:00Z', 'infinity', now(), 'infinity',
     'SEED', now(), 'SEED', now())
ON CONFLICT DO NOTHING;

-- 演示基线：策略版本固定为 1（与 demo-reset.sql 的断言一致）。
-- 运行期每次 role_* 写入由服务按 B8 同事务 +1，不要把本行当成增量逻辑。
UPDATE orgauth_core.tenant
   SET policy_version = 1,
       updated_by     = 'SEED',
       updated_at     = now()
 WHERE tenant_id = 'T-DEMO';

-- ---------------------------------------------------------------------------
-- 11b. 隔离归属快照回填（幂等；V25 的 /check 隔离判定只读这张快照）
--      归属行由 V25/V26 的 BEFORE INSERT 触发器在 org_unit 插入时自动写入，
--      这里只把「当前归属」投影成「当前快照」。ON CONFLICT/ NOT EXISTS 双重幂等：
--      重跑不新增版本，也不覆盖已有当前行。
-- ---------------------------------------------------------------------------
INSERT INTO orgauth_authz.authz_org_isolation_snapshot
    (tenant_id, org_unit_id, version_no, isolation_unit_id, isolation_path,
     record_status, valid_from, valid_to,
     transaction_from, transaction_to, source_message_id, synced_at)
SELECT m.tenant_id, m.org_unit_id,
       coalesce((SELECT max(s.version_no)
                   FROM orgauth_authz.authz_org_isolation_snapshot s
                  WHERE s.tenant_id = m.tenant_id
                    AND s.org_unit_id = m.org_unit_id), 0) + 1,
       m.isolation_unit_id, iu.path,
       'ACTIVE', m.valid_from, m.valid_to,
       now(), 'infinity'::timestamptz, NULL, now()
  FROM orgauth_org.org_isolation_membership m
  JOIN orgauth_org.isolation_unit iu
    ON iu.tenant_id = m.tenant_id
   AND iu.isolation_unit_id = m.isolation_unit_id
 WHERE m.tenant_id = 'T-DEMO'
   AND m.transaction_to = 'infinity'::timestamptz
   AND NOT EXISTS (
           SELECT 1 FROM orgauth_authz.authz_org_isolation_snapshot s
            WHERE s.tenant_id = m.tenant_id
              AND s.org_unit_id = m.org_unit_id
              AND s.transaction_to = 'infinity'::timestamptz)
ON CONFLICT DO NOTHING;

-- 结果自检（在事务内，RLS 上下文仍有效）
SELECT 'T-DEMO init done' AS result,
       (SELECT count(*) FROM orgauth_org.org_view_definition   WHERE tenant_id = 'T-DEMO') AS views,
       (SELECT count(*) FROM orgauth_org.org_unit              WHERE tenant_id = 'T-DEMO'
          AND transaction_to = 'infinity')                                                   AS org_units,
       (SELECT count(*) FROM orgauth_org.org_hierarchy         WHERE tenant_id = 'T-DEMO'
          AND transaction_to = 'infinity')                                                   AS hierarchies,
       (SELECT count(*) FROM orgauth_core.party                WHERE tenant_id = 'T-DEMO')  AS parties,
       (SELECT count(*) FROM orgauth_assign.assignment         WHERE tenant_id = 'T-DEMO'
          AND transaction_to = 'infinity')                                                   AS assignments,
       (SELECT count(*) FROM orgauth_authz.role                WHERE tenant_id = 'T-DEMO')  AS roles,
       (SELECT count(*) FROM orgauth_authz.permission          WHERE tenant_id = 'T-DEMO')  AS permissions,
       (SELECT count(*) FROM orgauth_authz.role_assignment     WHERE tenant_id = 'T-DEMO'
          AND transaction_to = 'infinity')                                                   AS role_assignments,
       (SELECT count(*) FROM orgauth_authz.scope_policy        WHERE tenant_id = 'T-DEMO')  AS scope_policies,
       (SELECT count(*) FROM orgauth_org.isolation_unit        WHERE tenant_id = 'T-DEMO'
          AND is_root)                                                                        AS root_units,
       (SELECT count(*) FROM orgauth_org.org_isolation_membership
         WHERE tenant_id = 'T-DEMO'
           AND transaction_to = 'infinity')                                                   AS isolation_memberships,
       (SELECT count(*) FROM orgauth_authz.authz_org_isolation_snapshot
         WHERE tenant_id = 'T-DEMO'
           AND transaction_to = 'infinity')                                                   AS isolation_snapshots;

COMMIT;

-- ---------------------------------------------------------------------------
-- 12. 仍然由接口回填的快照（G2）：本脚本**刻意不写** authz_assignment_snapshot。
--
--    隔离归属快照 authz_org_isolation_snapshot 已在 11b 内回填；
--    authz_assignment_snapshot / authz_org_path_snapshot / authz_org_view_snapshot
--    是派生表，由 authz 的全量回填接口从 assign/org 的 /internal 快照接口拉取后写入：
--
--      POST http://<authz>:18084/internal/v1/authz/snapshot/backfill?tenant_id=T-DEMO
--      Header: X-Internal-Timestamp / X-Internal-Token / X-Tenant-Id
--      Token = Base64(HMAC-SHA256(ORGAUTH_INTERNAL_TOKEN,
--                                timestamp + "\n" + tenant_id + "\n" + request_path))
--
--    部署脚本 start-services.sh 会在三个服务就绪后自动调用一次；手工排障时可按
--    该脚本末尾的 curl 片段执行。不要用 SQL 直接插快照行，否则会与消费者的
--    水位/对账逻辑产生不可见偏差。
-- ---------------------------------------------------------------------------
